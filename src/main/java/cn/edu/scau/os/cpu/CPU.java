package cn.edu.scau.os.cpu;

import cn.edu.scau.os.device.DeviceManager;
import cn.edu.scau.os.disk.FileSystem;
import cn.edu.scau.os.instruction.Instruction;
import cn.edu.scau.os.instruction.Opcode;
import cn.edu.scau.os.process.PCB;
import cn.edu.scau.os.process.Scheduler;
import cn.edu.scau.os.storage.MemoryManager;
import java.util.List;

/** 单CPU、独立寄存器、统一中断入口。每个脉冲最多执行一条原子指令。 */
public class CPU {
    public record CycleResult(int tick, int runningPid, String instruction, String event) { }
    public interface Host {
        int onArrive();
        void onTimeSliceExpired();
        void onIoComplete(List<DeviceManager.Device> finishedDevices);
        void onProgramEnd(PCB p);
        void onIllegalInstruction(PCB p, int opcode);
        void onProcessFault(PCB p, String reason);
        void onDeviceBlocked(PCB p, String deviceType, int duration);
        int onSchedule();
        void onIdlePreemptCheck();
        void onClockTick();
        void log(String message);
    }
    private final Scheduler scheduler;
    private final MemoryManager memory;
    private final DeviceManager devices;
    private final Host host;
    private final Object lock;
    private volatile boolean running;
    private volatile boolean paused;
    private volatile long periodMillis = 500;
    private volatile Thread thread;
    private long tick;
    private int ax, pc, ir, psw, sliceLeft;
    private String fault;
    private volatile String lastInstruction = "(尚未开始)";
    private volatile String lastEvent = "(等待启动)";

    public CPU(Scheduler scheduler, MemoryManager memory, DeviceManager devices, FileSystem fs, Host host, Object lock) {
        this.scheduler = scheduler; this.memory = memory; this.devices = devices; this.host = host; this.lock = lock;
    }
    public long tick() { return tick; }
    public String lastInstruction() { return lastInstruction; }
    public String lastEvent() { return lastEvent; }
    public boolean isRunning() { return running; }
    public boolean isPaused() { return paused; }
    public void setPaused(boolean value) { synchronized (lock) { paused = value; } }
    public long periodMillis() { return periodMillis; }
    public void setPeriodMillis(long ms) { periodMillis = Math.max(20, ms); }

    /** 启动后台模拟脉冲线程（守护线程），按 period 毫秒间隔推进系统时钟。 */
    public synchronized void start(long period) {
        if (thread != null && thread.isAlive()) return;
        setPeriodMillis(period);
        running = true;
        thread = new Thread(this::CPU, "sim-cpu");
        thread.setDaemon(true);
        thread.start();
    }

    /** 停止后台模拟脉冲线程并等待其退出（幂等）。 */
    public synchronized void stop() {
        running = false;
        Thread t = thread;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try { t.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (t.isAlive()) throw new IllegalStateException("CPU线程尚未停止");
        }
        thread = null;
    }

    /**
     * 无参 CPU 脉冲主循环：每轮持锁推进一个时间单位，释放锁后再按 volatile 周期休眠。
     * 调整速度仅修改 {@link #periodMillis}，不重建线程，也不在锁内 sleep 以免卡住界面刷新。
     */
    public void CPU() {
        while (running && Thread.currentThread() == thread) {
            synchronized (lock) {
                if (!paused && running) {
                    try { cycle(); }
                    catch (RuntimeException e) { paused = true; host.log("[模拟暂停] " + e.getMessage()); }
                }
            }
            try { Thread.sleep(paused ? 60 : periodMillis); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
    }

    public void reset() {
        tick = 0; ax = pc = ir = psw = sliceLeft = 0; fault = null;
        lastInstruction = "(尚未开始)"; lastEvent = "(等待启动)";
    }

    /** 保存现场：将当前 CPU 寄存器（AX、PC、IR、PSW）与剩余时间片写回进程 PCB。 */
    public void saveContext(PCB p) {
        if (p == null) return;
        p.ax = ax; p.pc = pc; p.ir = ir; p.psw = psw; p.timeSliceLeft = sliceLeft;
    }

    /** 恢复现场：将目标进程 PCB 中保存的寄存器与时间片装入 CPU，准备继续执行。 */
    public void restoreContext(PCB p) {
        ax = p.ax; pc = p.pc; ir = p.ir; psw = p.psw; sliceLeft = p.timeSliceLeft; fault = null;
    }

    /** 单步执行：推进一个时间单位并保持暂停状态，便于逐步观察。 */
    public CycleResult step() {
        synchronized (lock) {
            paused = true;
            return cycle();
        }
    }

    /**
     * 推进一个模拟时间单位（完整脉冲五步）：
     * <ol>
     *   <li>推进本拍开始前已占用设备的倒计时，完成则置 I/O 中断位；</li>
     *   <li>在取指前集中处理 PSW 中断（I/O → 结束/异常 → 时间片到）；</li>
     *   <li>检查随机到达新进程，若有进程就绪则让闲逛进程 P0 让位并调度；</li>
     *   <li>最多执行一条原子用户指令，仅向实际执行的进程扣减 1 拍时间片；</li>
     *   <li>系统时钟递增 1。</li>
     * </ol>
     */
    public CycleResult cycle() {
        synchronized (lock) {
            // ① 仅推进本单位开始前已占用的设备；本拍新申请的设备从下一拍开始计时。
            List<DeviceManager.Device> finished = devices.tick();
            if (!finished.isEmpty()) psw |= InterruptPSW.BIT_IO;
            // ② 集中处理待决中断。
            handleInterrupts(finished);
            // ③ 随机到达新进程、闲逛进程让位与进程调度。
            host.onArrive();
            host.onIdlePreemptCheck();
            if (scheduler.running() == null) host.onSchedule();
            // ④ 执行一条用户指令并结算时间片。
            PCB p = scheduler.running();
            if (p == null || p.pid == Scheduler.IDLE_PID) {
                lastInstruction = "(闲逛)"; lastEvent = "就绪队列为空，CPU运行闲逛进程";
            } else {
                sliceLeft--; // 仅向本次真正执行的进程计费；阻塞后新投运进程保留完整时间片。
                try { executeOne(p); }
                catch (RuntimeException e) {
                    fault = e.getMessage();
                    psw |= InterruptPSW.BIT_END;
                    lastEvent = "进程异常：" + fault;
                }
                if (scheduler.running() == p) {
                    // 若恰在片末遇到 end/异常，优先处理结束中断，不再置时间片中断位。
                    if (sliceLeft == 0 && (psw & InterruptPSW.BIT_END) == 0) psw |= InterruptPSW.BIT_SCHEDULE;
                    saveContext(p);
                }
            }
            // ⑤ 推进系统时钟。
            tick++;
            host.onClockTick();
            return new CycleResult((int) tick, scheduler.runningPid(), lastInstruction, lastEvent);
        }
    }

    /**
     * 集中处理三类模拟中断（优先级：I/O 完成 → 程序结束/异常 → 时间片到）。
     * 当程序结束与时间片到同时发生时，清除时间片标志并直接撤销进程，避免把已结束进程重新排队。
     */
    private void handleInterrupts(List<DeviceManager.Device> finished) {
        if ((psw & InterruptPSW.BIT_IO) != 0) {
            psw &= ~InterruptPSW.BIT_IO;
            host.onIoComplete(finished);
        }
        PCB p = scheduler.running();
        if (p == null) return;
        if ((psw & InterruptPSW.BIT_END) != 0) {
            psw &= ~(InterruptPSW.BIT_END | InterruptPSW.BIT_SCHEDULE);
            saveContext(p);
            String reason = fault;
            fault = null;
            if (reason == null) host.onProgramEnd(p); else host.onProcessFault(p, reason);
        } else if ((psw & InterruptPSW.BIT_SCHEDULE) != 0) {
            psw &= ~InterruptPSW.BIT_SCHEDULE;
            saveContext(p);
            host.onTimeSliceExpired();
        }
    }

    /**
     * 取指、存储保护校验、译码并原子执行一条单字节指令。
     * 合法指令先推进 PC 再执行（含设备申请），确保阻塞唤醒后从下一条继续，不重复申请设备。
     */
    private void executeOne(PCB p) {
        // 存储保护：核对真实分区、PCB 基址/限长以及逻辑 PC 边界，防止越界读取其他进程分区。
        var partition = memory.partitionOf(p.pid);
        if (partition == null || partition.start != p.memBase || partition.size != p.memSize
                || !memory.checkAccess(p.pid, p.memBase + pc, 1))
            throw new IllegalStateException("存储保护：P" + p.pid + "取指越界，PC=" + pc);
        ir = memory.readByte(p.pid, pc);
        Instruction ins = new Instruction(pc, ir, Opcode.operand(ir), 1, Opcode.mnemonic(ir));
        lastInstruction = "P" + p.pid + " " + String.format("%04X: %s", pc, ins.text());
        if (!ins.isLegal()) {
            host.onIllegalInstruction(p, ir);
            throw new IllegalStateException("非法指令0x" + String.format("%02X", ir));
        }
        // 先推进 PC 指向下一条指令，再执行当前指令。
        pc++;
        if (ins.isAssign()) { ax = ins.operand(); lastEvent = "执行x=" + ax; }
        else if (ir == Opcode.OP_INC) { ax = Math.min(255, ax + 1); lastEvent = "执行x++ → x=" + ax; }
        else if (ir == Opcode.OP_DEC) { ax = Math.max(0, ax - 1); lastEvent = "执行x-- → x=" + ax; }
        else if (ins.isEnd()) {
            psw |= InterruptPSW.BIT_END;
            lastEvent = "程序结束中断待处理";
        } else if (ins.isDevice()) {
            if (ins.operand() == 0) { lastEvent = "零时间I/O立即完成"; return; }
            DeviceManager.Device d = devices.assign(ins.deviceName(), p.pid, ins.operand());
            if (d == null) devices.enqueueWait(ins.deviceName(), p.pid, ins.operand());
            psw &= ~InterruptPSW.BIT_SCHEDULE;
            saveContext(p);
            lastEvent = d == null ? "P" + p.pid + "等待设备" + ins.deviceName()
                    : "P" + p.pid + "使用设备" + d.name();
            host.onDeviceBlocked(p, ins.deviceName(), ins.operand());
        }
    }
}
