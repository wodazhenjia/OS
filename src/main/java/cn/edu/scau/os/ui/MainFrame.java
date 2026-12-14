package cn.edu.scau.os.ui;

import cn.edu.scau.os.app.CrashReporter;
import cn.edu.scau.os.disk.DiskLayout;
import cn.edu.scau.os.kernel.Kernel;
import cn.edu.scau.os.instruction.Assembler;
import cn.edu.scau.os.storage.MemoryManager;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.JTree;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.TitledBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.GridLayout;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.List;
import java.util.function.Function;

/**
 * 主窗口：严格按指导书"图 1 模拟操作系统的屏幕显示布局和内容"组织面板。
 *
 * <p>图 1 要求的显示区块与实现对应关系：</p>
 * <pre>
 *   系统时钟                      → 状态盒 "系统时钟"
 *   CPU（正在运行进程 ID / 时间片）→ 状态盒 "正在运行进程 ID"、"时间片"
 *   用户命令接口                  → 顶部命令输入框 + 右侧命令日志
 *   就绪队列进程 ID                → 文本盒 "就绪队列进程 ID"
 *   阻塞队列进程 ID、等待时间       → 文本盒 "阻塞队列进程 ID，等待时间"
 *   执行进程中间结果               → 文本盒 "执行进程中间结果"
 *   磁盘目录结构                  → JTree
 *   正在执行的指令                 → 文本盒 "正在执行的指令"
 *   进程执行完，显示结果            → 文本盒 "进程执行完，显示结果"
 *   主存用户区使用情况             → 自绘彩色内存条
 *   磁盘使用情况                  → 自绘 16×16 盘块位图
 *   设备使用情况：是否分配，占用进程，等待进程 → 表格化文本盒
 * </pre>
 */
public class MainFrame extends JFrame {

    private final Kernel kernel;
    private final Timer refreshTimer;

    // ---- 状态显示控件 ----
    private final JLabel clockValue = bigLabel("0");
    private final JLabel runningValue = bigLabel("—");
    private final JLabel sliceValue = bigLabel("6");
    private final JTextArea readyArea = monoArea(3);
    private final JTextArea blockedArea = monoArea(3);
    private final JTextArea resultArea = monoArea(4);
    private final JTextArea instrArea = monoArea(4);
    private final JTextArea memText = monoArea(3);
    private final JTextArea diskText = monoArea(3);
    private final JTextArea deviceArea = monoArea(7);
    private final JTextArea pcbArea = monoArea(12);
    private final JTextArea cmdLog = monoArea(10);
    private final JTextArea cmdArea = createCommandInput(this::runCommand);

    // ---- 自绘面板 ----
    private final DrawPanel memPanel = new DrawPanel();
    private final DrawPanel diskPanel = new DrawPanel();

    private final DirectoryTree dirTree = new DirectoryTree();
    private final JCheckBox showFrozen = new JCheckBox("冻结视图（便于观察）");

    /** 时间单位长度范围（毫秒）：50 最快，1500 最慢。 */
    private static final int MIN_PULSE_MS = 50;
    private static final int MAX_PULSE_MS = 1500;

    private final JLabel speedValue = new JLabel("  —  ");
    private JSlider speedSlider;   // 在 buildSouth() 里创建，菜单"调整时间单位长度"也用它
    private final java.util.EnumMap<MemoryManager.Fit, javax.swing.JRadioButtonMenuItem> fitMenuItems =
            new java.util.EnumMap<>(MemoryManager.Fit.class);

    private Kernel.Snapshot last;
    /** 内核线程只允许停止一次（windowClosed 与“退出”都会调用）。 */
    private final java.util.concurrent.atomic.AtomicBoolean shutdownFinished =
            new java.util.concurrent.atomic.AtomicBoolean();
    /** 界面刷新失败后置位，避免 200ms 定时器反复抛同一个异常。 */
    private boolean refreshBroken;

    public MainFrame(Kernel kernel) {
        super("SimOS —— 模拟操作系统（题目六）");
        this.kernel = kernel;

        // 关窗不再直接 DISPOSE：先确认，再走统一的退出路径
        setDefaultCloseOperation(javax.swing.WindowConstants.DO_NOTHING_ON_CLOSE);
        // 按屏幕自适应：保证图 1 的四列布局在小屏上也能完整显示
        java.awt.Rectangle screen = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                .getMaximumWindowBounds();
        int w = Math.min(screen.width, Math.max(900, Math.min(1800, (int) (screen.width * 0.97))));
        int h = Math.min(screen.height, Math.max(650, Math.min(1040, (int) (screen.height * 0.95))));
        setSize(w, h);
        setLocation(screen.x + (screen.width - w) / 2, screen.y + Math.max(0, (screen.height - h) / 2));
        setLayout(new BorderLayout(6, 6));
        setJMenuBar(buildMenuBar());

        add(buildCenter(), BorderLayout.CENTER);
        add(buildSouth(), BorderLayout.SOUTH);

        // 界面刷新：每 200ms 取一次快照重画；单帧异常只停刷新，不让定时器反复抛
        refreshTimer = new Timer(200, e -> {
            if (refreshBroken) {
                return;
            }
            try {
                refresh();
            } catch (RuntimeException failure) {
                onRefreshFailure(failure);
            }
        });
        refreshTimer.start();
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosing(java.awt.event.WindowEvent e) {
                if (confirmExit()) {
                    quitApplication();
                }
            }

            @Override
            public void windowClosed(java.awt.event.WindowEvent e) {
                // dispose() 之后才到这里，作最后的资源兜底
                refreshTimer.stop();
                shutdownKernelQuietly();
            }
        });

        appendLog(Kernel.helpText());
        appendLog("提示：修改 disk 文件前请先暂停；点击“暂停”可冻结模拟以便观察。");
    }

    // ==================================================================
    // 布局
    // ==================================================================

    private JMenuBar buildMenuBar() {
        JMenuBar bar = new JMenuBar();

        JMenu sim = new JMenu("模拟控制");
        JMenuItem pause = new JMenuItem("暂停 / 继续");
        pause.addActionListener(e -> {
            kernel.cpu().setPaused(!kernel.cpu().isPaused());
            appendLog(kernel.cpu().isPaused() ? "模拟已暂停" : "模拟已继续");
        });
        JMenuItem rate = new JMenuItem("调整时间单位长度…");
        rate.addActionListener(e -> {
            final JSlider s = new JSlider(MIN_PULSE_MS, MAX_PULSE_MS,
                    (int) Math.max(MIN_PULSE_MS, Math.min(MAX_PULSE_MS, kernel.pulseMillis())));
            s.setInverted(true);          // 与底部滑块一致：向左更慢
            s.setMajorTickSpacing(250);
            s.setPaintTicks(true);
            s.setPaintLabels(true);
            final JLabel show = new JLabel(speedText(s.getValue()), JLabel.CENTER);
            s.addChangeListener(ev -> show.setText(speedText(s.getValue())));
            JPanel box = new JPanel(new BorderLayout(4, 6));
            box.add(new JLabel("向左＝一个时间单位更长（更慢），向右＝更短（更快）："), BorderLayout.NORTH);
            box.add(s, BorderLayout.CENTER);
            box.add(show, BorderLayout.SOUTH);
            int ok = JOptionPane.showConfirmDialog(this, box, "调整时间单位长度",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
            if (ok == JOptionPane.OK_OPTION) {
                int v = s.getValue();
                if (speedSlider != null) {
                    speedSlider.setValue(v);       // 由监听器统一改周期并刷新标签
                } else {
                    kernel.setPulseMillis(v);
                }
                appendLog("时间单位长度：" + speedText(v));
            }
        });
        JMenuItem step = new JMenuItem("单步执行一个时间单位");
        step.addActionListener(e -> stepOnce());
        JMenuItem resume = new JMenuItem("恢复界面刷新（刷新异常停止后使用）");
        resume.addActionListener(e -> resumeRefresh());
        JMenuItem editor = new JMenuItem("汇编编辑器（写源码 → 编译 → 保存为 .e）");
        editor.addActionListener(e -> {
            appendLog("打开汇编编辑器：源码按行编写，// 或 # 之后为注释；"
                    + "保存后可用 run 命令创建进程运行。");
            AsmEditorDialog dialog = new AsmEditorDialog(this, kernel);
            dialog.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override
                public void windowClosed(java.awt.event.WindowEvent ev) {
                    refreshSafely();
                    appendLog("汇编编辑器已关闭。");
                }
            });
            dialog.setVisible(true);
        });
        JMenuItem reset = new JMenuItem("重新初始化（格式化当前分区）");
        reset.addActionListener(e -> {
            if (!Confirmations.destructive(this, "重新初始化模拟系统",
                    "将清空当前分区：" + kernel.location() + "。\n"
                            + "完整256块分区重建演示数据，小分区建立空文件系统；其他分区保留。\n"
                            + "正在运行的进程、内存分配与现有的文件修改都会丢失。\n\n"
                            + "确定重新初始化吗？")) {
                appendLog("已取消重新初始化");
                return;
            }
            kernel.initialize((int) System.currentTimeMillis());
            appendLog("已重新初始化模拟系统");
            refreshSafely();
        });
        JMenuItem quit = new JMenuItem("退出");
        quit.addActionListener(e -> {
            if (confirmExit()) {
                quitApplication();
            }
        });
        sim.add(pause);
        sim.add(step);
        sim.add(resume);
        sim.add(rate);
        javax.swing.JCheckBoxMenuItem arrivals = new javax.swing.JCheckBoxMenuItem("自动随机创建进程", kernel.autoArrivalsEnabled());
        arrivals.addActionListener(e -> kernel.setAutoArrivals(arrivals.isSelected()));
        sim.add(arrivals);
        sim.addSeparator();
        sim.add(editor);
        sim.addSeparator();
        sim.add(reset);
        sim.addSeparator();
        sim.add(quit);

        JMenu fit = new JMenu("存储管理算法");
        javax.swing.ButtonGroup fitGroup = new javax.swing.ButtonGroup();
        MemoryManager.Fit currentFit = kernel.memoryFit();
        for (MemoryManager.Fit f : MemoryManager.Fit.values()) {
            javax.swing.JRadioButtonMenuItem it = new javax.swing.JRadioButtonMenuItem(fitLabel(f), f == currentFit);
            it.addActionListener(e -> {
                kernel.setMemoryFit(f);
                appendLog("存储管理算法切换为：" + it.getText());
                refreshSafely();
            });
            fitGroup.add(it);
            fitMenuItems.put(f, it);
            fit.add(it);
        }

        JMenu help = new JMenu("帮助");
        JMenuItem cmd = new JMenuItem("命令用法");
        cmd.addActionListener(e -> JOptionPane.showMessageDialog(this, Kernel.helpText(), "命令用法", JOptionPane.INFORMATION_MESSAGE));
        JMenuItem about = new JMenuItem("关于 / 设计说明");
        about.addActionListener(e -> JOptionPane.showMessageDialog(this,
                "SimOS —— 《操作系统分析与设计实习》题目六 模拟操作系统实现\n\n"
                        + "指令集（每条指令 1 字节）：\n"
                        + "  0x00-0x63  x=?   赋值，立即数 0~99\n"
                        + "  0x64       x++   x 加 1\n"
                        + "  0x65       x--   x 减 1\n"
                        + "  0x80-0x89 / 0x90-0x99 / 0xA0-0xA9  A/B/C设备，低位时间0~9\n"
                        + "  0x66       end   结束\n\n"
                        + DiskLayout.describe() + "\n\n"
                        + "说明：指导书要求“FAT 占第 0、1 块”与“FAT 有 256 项（每项 1 字节）”"
                        + "无法同时成立；本项目保留 256 项 FAT，因此 FAT 占 0~3 块、根目录移到第 4 块。",
                "关于 SimOS", JOptionPane.INFORMATION_MESSAGE));
        help.add(cmd);
        help.add(about);

        bar.add(sim);
        bar.add(fit);
        bar.add(help);
        return bar;
    }

    private JPanel buildCenter() {
        JPanel root = new JPanel(new BorderLayout(6, 6));

        // 上部：图 1 的 11 个区块
        JPanel top = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(4, 4, 4, 4);
        c.fill = GridBagConstraints.BOTH;
        c.weightx = 1;
        c.weighty = 1;
        c.gridy = 0;

        JLabel cmdHint = new JLabel("<html>在下方输入命令（支持多行顺序执行）<br>Enter 换行，Ctrl+Enter 或点按钮执行</html>");
        cmdHint.setBorder(BorderFactory.createEmptyBorder(0, 6, 0, 6));
        row(top, c, 0,
                tile("系统时钟", clockValue),
                tile("运行进程 / CPU", runningValue),
                tile("时间片", sliceValue),
                wideTile("用户命令接口", cmdHint));

        row(top, c, 1,
                textTile("就绪队列进程 ID", readyArea),
                textTile("阻塞队列进程 ID，等待时间", blockedArea),
                textTile("执行进程中间结果", resultArea),
                treeTile("磁盘目录结构", dirTree));

        memPanel.setBorder(titled("用户内存（512字节）"));
        diskPanel.setBorder(titled("磁盘使用情况（256块，16×16）"));
        row(top, c, 2,
                textTile("最近执行的指令", instrArea),
                textTile("进程执行完，显示结果", resultAreaAlt()),
                memPanel,
                diskPanel);

        row(top, c, 3,
                textTile("设备状态 / 等待队列", deviceArea),
                textTile("内存分配表 / 磁盘摘要", memText),
                textTile("PCB 区（最多 10 个）", pcbArea),
                textTile("磁盘与 FAT 摘要", diskText));

        top.setPreferredSize(new Dimension(1100, 502));
        JScrollPane scroll = new JScrollPane(top);
        scroll.getVerticalScrollBar().setUnitIncrement(24);
        root.add(scroll, BorderLayout.CENTER);
        return root;
    }

    private final JTextArea resultAlt = monoArea(4);

    private JTextArea resultAreaAlt() {
        return resultAlt;
    }

    private JPanel buildSouth() {
        JPanel south = new JPanel(new BorderLayout(6, 6));

        JPanel cmdRow = new JPanel(new BorderLayout(6, 0));
        JButton run = new JButton("执行命令 (Ctrl+Enter)");
        run.setToolTipText("顺序执行输入框中的一条或多条命令（Enter 换行，Ctrl+Enter 执行，自动忽略 # / // 注释）");
        JButton clear = new JButton("清空");
        clear.setToolTipText("清空命令输入框");
        JButton step = new JButton("单步");
        JButton pause = new JButton("暂停/继续");

        run.addActionListener(e -> runCommand());
        clear.addActionListener(e -> {
            cmdArea.setText("");
            cmdArea.requestFocusInWindow();
        });
        step.addActionListener(e -> stepOnce());
        pause.addActionListener(e -> {
            kernel.cpu().setPaused(!kernel.cpu().isPaused());
            appendLog(kernel.cpu().isPaused() ? "模拟已暂停" : "模拟已继续");
        });

        JPanel buttons = new JPanel(new GridLayout(2, 1, 0, 4));
        JPanel primaryButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        JPanel simButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        primaryButtons.add(run);
        primaryButtons.add(clear);
        simButtons.add(step);
        simButtons.add(pause);
        simButtons.add(showFrozen);
        buttons.add(primaryButtons);
        buttons.add(simButtons);

        JLabel cmdLabel = new JLabel("命令：");
        cmdLabel.setVerticalAlignment(JLabel.TOP);
        cmdLabel.setBorder(BorderFactory.createEmptyBorder(4, 4, 0, 0));
        JScrollPane cmdScroll = new JScrollPane(cmdArea);
        cmdScroll.setPreferredSize(new Dimension(520, 68));

        cmdRow.add(cmdLabel, BorderLayout.WEST);
        cmdRow.add(cmdScroll, BorderLayout.CENTER);
        cmdRow.add(buttons, BorderLayout.EAST);

        JPanel speed = new JPanel(new BorderLayout(6, 0));
        JLabel speedCaption = new JLabel("时间单位长度：");
        speedValue.setPreferredSize(new Dimension(255, 30));
        speedSlider = new JSlider(MIN_PULSE_MS, MAX_PULSE_MS,
                (int) Math.max(MIN_PULSE_MS, Math.min(MAX_PULSE_MS, kernel.pulseMillis())));
        // 反过来放：向左 = 更长 = 更慢，向右 = 更短 = 更快
        speedSlider.setInverted(true);
        speedSlider.setMajorTickSpacing(250);
        speedSlider.setPaintTicks(true);
        speedSlider.setToolTipText(pulseTooltip(speedSlider.getValue()));
        speedSlider.addChangeListener(e -> {
            int v = speedSlider.getValue();
            speedSlider.setToolTipText(pulseTooltip(v));
            kernel.setPulseMillis(v);
            updateSpeedText();
        });

        JPanel speedLabels = new JPanel(new BorderLayout());
        JLabel slow = new JLabel("慢 1500");
        slow.setFont(speedCaption.getFont().deriveFont(11f));
        JLabel fast = new JLabel("50 快");
        fast.setFont(speedCaption.getFont().deriveFont(11f));
        speedLabels.add(slow, BorderLayout.WEST);
        speedLabels.add(fast, BorderLayout.EAST);

        JPanel speedBody = new JPanel(new BorderLayout());
        speedBody.add(speedLabels, BorderLayout.NORTH);
        speedBody.add(speedSlider, BorderLayout.CENTER);

        speed.add(speedCaption, BorderLayout.WEST);
        speed.add(speedBody, BorderLayout.CENTER);
        speed.add(speedValue, BorderLayout.EAST);

        JPanel north = new JPanel(new BorderLayout(0, 4));
        north.add(cmdRow, BorderLayout.CENTER);
        north.add(speed, BorderLayout.SOUTH);

        JScrollPane logScroll = new JScrollPane(cmdLog);
        logScroll.setBorder(titled("运行日志（命令结果 + 内核事件）"));
        logScroll.setPreferredSize(new Dimension(900, 200));

        south.add(north, BorderLayout.NORTH);
        south.add(logScroll, BorderLayout.CENTER);
        return south;
    }

    private static void row(JPanel p, GridBagConstraints c, int y, java.awt.Component... comps) {
        c.gridy = y;
        c.weighty = y == 0 ? 0 : 1;
        for (int i = 0; i < comps.length; i++) {
            c.gridx = i;
            c.weightx = (comps.length == 4) ? 1 : 1;
            comps[i].setMinimumSize(new Dimension(180, y == 0 ? 60 : y == 2 ? 180 : 115));
            p.add(comps[i], c);
        }
    }

    // ==================================================================
    // 组件工厂
    // ==================================================================

    private static JLabel bigLabel(String text) {
        JLabel l = new JLabel(text, JLabel.CENTER);
        l.setFont(new Font(Font.MONOSPACED, Font.BOLD, 17));
        l.setForeground(new Color(0x1B4F9C));
        return l;
    }

    static JTextArea createCommandInput(Runnable onExecute) {
        JTextArea area = new JTextArea(3, 40);
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        area.setLineWrap(false);
        area.setTabSize(4);
        var inputMap = area.getInputMap(JComponent.WHEN_FOCUSED);
        var actionMap = area.getActionMap();
        inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK), "simos.exec");
        if (!GraphicsEnvironment.isHeadless()) {
            int menuMask = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
            if (menuMask != InputEvent.CTRL_DOWN_MASK) {
                inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, menuMask), "simos.exec");
            }
        }
        actionMap.put("simos.exec", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                onExecute.run();
            }
        });
        return area;
    }

    static JTextArea monoArea(int rows) {
        JTextArea a = new JTextArea(rows, 14);
        a.setEditable(false);
        a.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        a.setBackground(new Color(0xFAFBFF));
        TextAreaUpdates.installCaret(a);
        return a;
    }

    static TitledBorder titled(String title) {
        TitledBorder b = BorderFactory.createTitledBorder(BorderFactory.createEtchedBorder(), title);
        b.setTitleFont(new Font("Microsoft YaHei", Font.BOLD, 11));
        return b;
    }

    private static JPanel tile(String title, JLabel value) {
        JPanel p = new JPanel(new BorderLayout());
        p.setBorder(titled(title));
        p.add(value, BorderLayout.CENTER);
        return p;
    }

    private static JPanel tile(String title, java.awt.Component comp) {
        JPanel p = new JPanel(new BorderLayout());
        p.setBorder(titled(title));
        p.add(comp, BorderLayout.CENTER);
        return p;
    }

    private static JPanel wideTile(String title, java.awt.Component comp) {
        return tile(title, comp);
    }

    private static JPanel textTile(String title, JTextArea area) {
        JPanel p = new JPanel(new BorderLayout());
        p.setBorder(titled(title));
        p.add(new JScrollPane(area), BorderLayout.CENTER);
        return p;
    }

    private static JPanel treeTile(String title, JTree tree) {
        JPanel p = new JPanel(new BorderLayout());
        p.setBorder(titled(title));
        tree.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        tree.setRootVisible(true);
        p.add(new JScrollPane(tree), BorderLayout.CENTER);
        return p;
    }

    // ==================================================================
    // 刷新与命令
    // ==================================================================

    private void runCommand() {
        String text = cmdArea.getText();
        List<String> commands = Kernel.parseCommands(text);
        if (commands.isEmpty()) {
            if (!text.isBlank()) {
                cmdArea.setText("");
            }
            return;
        }
        if (commands.size() == 1) {
            String line = commands.get(0);
            // 危险命令先确认；确认放在 exec 之前，避免持有内核锁弹模态框
            if (Kernel.isDestructiveCommand(line)
                    && !Confirmations.destructive(this, "危险操作", Kernel.destructiveDetail(line))) {
                appendLog("已取消：" + line);
                return;
            }
            cmdArea.setText("");
            Kernel.CommandResult r = kernel.exec(line);
            logCommandResult(line, r);
            refreshSafely();
            return;
        }

        boolean hasDestructive = commands.stream().anyMatch(Kernel::isDestructiveCommand);
        int succeeded = 0;
        int failed = 0;
        int cancelled = 0;
        if (!hasDestructive) {
            cmdArea.setText("");
            for (Kernel.CommandExecution item : kernel.execBatch(commands)) {
                logCommandResult(item.command(), item.result());
                if (item.result().ok()) {
                    succeeded++;
                } else {
                    failed++;
                }
            }
        } else {
            int executed = 0;
            for (int i = 0; i < commands.size(); i++) {
                String line = commands.get(i);
                if (Kernel.isDestructiveCommand(line)) {
                    if (executed > 0) {
                        refreshSafely();
                    }
                    String detail = "即将执行第 " + (i + 1) + "/" + commands.size() + " 条命令：\n"
                            + line + "\n\n" + Kernel.destructiveDetail(line);
                    if (!Confirmations.destructive(this, "危险操作", detail)) {
                        appendLog("已取消：" + line);
                        cancelled++;
                        continue;
                    }
                }
                Kernel.CommandResult r = kernel.exec(line);
                executed++;
                logCommandResult(line, r);
                if (r.ok()) {
                    succeeded++;
                } else {
                    failed++;
                }
            }
            if (executed > 0) {
                cmdArea.setText("");
            }
        }
        String summary = String.format("[批量执行完成：共 %d 条，成功 %d 条，失败 %d 条%s]",
                commands.size(), succeeded, failed, cancelled > 0 ? "，已取消 " + cancelled + " 条" : "");
        appendLog(summary);
        refreshSafely();
    }

    private void logCommandResult(String line, Kernel.CommandResult r) {
        appendLog("$ " + line);
        if (!r.message().isEmpty()) {
            appendLog(r.ok() ? r.message() : "[失败] " + r.message());
        }
    }

    /** 供其他窗口（如汇编编辑器）向主窗口日志追加内容。 */
    public void appendLog(String text) {
        TextAreaUpdates.appendLog(cmdLog, text);
    }

    private void refresh() {
        if (showFrozen.isSelected() && last != null) {
            return;
        }
        Kernel.Snapshot s = kernel.snapshot();
        last = s;
        render(s);
    }

    /** 刷新失败不向事件分发线程抛出，而是停掉定时器并给出可恢复的提示。 */
    private void refreshSafely() {
        if (refreshBroken) {
            return;
        }
        try {
            refresh();
        } catch (RuntimeException failure) {
            onRefreshFailure(failure);
        }
    }

    /** 单步：执行一个时间单位后立刻刷新；异常处理与定时刷新一致。 */
    private void stepOnce() {
        kernel.cpu().step();
        refreshSafely();
    }

    // ==================================================================
    // 退出、关窗与刷新异常兜底
    // ==================================================================

    /** 关窗与菜单“退出”共用同一个确认。 */
    private boolean confirmExit() {
        return Confirmations.choose(this, "退出 SimOS",
                "将停止模拟线程并退出程序。\n\n"
                        + "模拟磁盘 runtime/disk.img 会保留，但当前进程、内存与队列状态不会保存。\n\n"
                        + "确定退出吗？",
                "退出", "取消");
    }

    /** 无论停止线程是否成功，都必须释放窗口并结束进程。 */
    private void quitApplication() {
        try {
            refreshTimer.stop();
            shutdownKernelQuietly();
        } finally {
            try {
                dispose();
            } catch (RuntimeException ignored) {
                // 释放失败也要退出
            }
            System.exit(0);
        }
    }

    /** 幂等：CPU.stop() 在线程 2 秒内没有停下时会抛 IllegalStateException。 */
    private void shutdownKernelQuietly() {
        if (!shutdownFinished.compareAndSet(false, true)) {
            return;
        }
        try {
            kernel.shutdown();
        } catch (RuntimeException failure) {
            String message = "停止模拟线程失败（进程仍会退出）：" + failure.getMessage();
            appendLog("[警告] " + message);
            System.err.println(message);
        }
    }

    private void onRefreshFailure(RuntimeException failure) {
        if (refreshBroken) {
            return;
        }
        refreshBroken = true;
        refreshTimer.stop();
        appendLog("[错误] 界面刷新失败，已停止自动刷新：" + failure);
        CrashReporter.record("界面刷新失败", failure);
        Object[] options = {"恢复刷新", "退出程序"};
        int choice = JOptionPane.showOptionDialog(this,
                "界面刷新出现异常，自动刷新已停止。\n模拟内核可能仍在后台推进。\n\n"
                        + "可以点「恢复刷新」重试，或退出程序。\n\n"
                        + "原因：" + failure.getMessage(),
                "界面刷新已停止", JOptionPane.DEFAULT_OPTION, JOptionPane.ERROR_MESSAGE,
                null, options, options[1]);
        if (choice == 0) {
            resumeRefresh();
        } else {
            quitApplication();
        }
    }

    private void resumeRefresh() {
        if (!refreshBroken) {
            appendLog("界面刷新正常，无需恢复");
            return;
        }
        refreshBroken = false;
        try {
            refresh();
            refreshTimer.start();
            appendLog("已恢复界面自动刷新");
        } catch (RuntimeException failure) {
            onRefreshFailure(failure);
        }
    }

    // ==================================================================
    // 时间单位长度（脉冲周期）
    // ==================================================================

    /** 顶部/右侧的当前速度文字，例如 "500 ms/单位（≈2.0 单位/秒）"。 */
    private String speedText(int ms) {
        if (ms <= 0) {
            return "—";
        }
        return ms + " ms/单位（≈" + String.format("%.1f", 1000.0 / ms) + " 单位/秒）";
    }

    private String pulseTooltip(int ms) {
        return "一个时间单位 = " + speedText(ms) + "；向左拖动变慢，向右拖动变快";
    }

    /** 把当前实际周期同步显示到滑块右侧标签（供滑块/菜单/刷新三处调用）。 */
    private void updateSpeedText() {
        long ms = kernel.pulseMillis();
        speedValue.setText("  " + speedText((int) ms) + "  ");
        if (speedSlider != null && speedSlider.getValue() != ms
                && ms >= MIN_PULSE_MS && ms <= MAX_PULSE_MS) {
            speedSlider.setValue((int) ms);
        }
    }

    private void render(Kernel.Snapshot s) {
        cmdArea.setToolTipText("当前分区与目录：" + s.location() + "（支持多行顺序执行，Enter 换行，Ctrl+Enter 执行）");
        javax.swing.JRadioButtonMenuItem fitItem = fitMenuItems.get(s.memoryFit());
        if (fitItem != null && !fitItem.isSelected()) {
            fitItem.setSelected(true);
        }
        clockValue.setText(String.valueOf(s.systemClock()));
        updateSpeedText();
        Kernel.PcbView running = s.pcbs().stream().filter(p -> "运行".equals(p.state())).findFirst().orElse(null);
        runningValue.setText(running == null ? "—" : "P" + running.pid() + "  " + running.name());
        sliceValue.setText(running == null ? "—" : String.valueOf(running.timeSliceLeft()));

        TextAreaUpdates.setText(readyArea, formatIds(s.readyQueue()));
        TextAreaUpdates.setText(blockedArea, formatBlocked(s));
        TextAreaUpdates.setText(resultArea, running == null ? "—" : "P" + running.pid() + "  x = " + running.ax() + "  PC = " + running.pc());
        TextAreaUpdates.setText(instrArea, s.currentInstruction() + "\n事件：" + s.lastEvent());
        TextAreaUpdates.setText(resultAlt, String.join("\n", s.results()));
        TextAreaUpdates.setText(deviceArea, formatDevices(s));
        TextAreaUpdates.setText(memText, formatMemory(s));
        TextAreaUpdates.setText(diskText, formatDisk(s));
        TextAreaUpdates.setText(pcbArea, formatPcbs(s));

        dirTree.update(s.rootChildren());
        memPanel.setOwners(s.memoryOwners());
        diskPanel.setFat(s.fat());
        memPanel.repaint();
        diskPanel.repaint();

        // 内核日志增量追加
        for (Kernel.LogEntry entry : kernel.logEntriesAfter(lastLogSequence)) {
            appendLog(entry.text());
            lastLogSequence = entry.sequence();
        }
    }

    private long lastLogSequence;

    private static String formatIds(List<Integer> ids) {
        if (ids.isEmpty()) {
            return "(空)";
        }
        StringBuilder sb = new StringBuilder();
        for (int id : ids) {
            sb.append("P").append(id).append(' ');
        }
        return sb.toString().trim();
    }

    private String formatBlocked(Kernel.Snapshot s) {
        if (s.blockedQueue().isEmpty()) {
            return "(空)";
        }
        StringBuilder sb = new StringBuilder();
        for (int pid : s.blockedQueue()) {
            Kernel.PcbView v = s.pcbs().get(pid);
            sb.append("P").append(pid).append("  ").append(v.blockReason())
                    .append(" 已等待 ").append(Math.max(0, s.systemClock() - v.blockedSince())).append(" 单位")
                    .append(v.device() == null || v.device().equals("—") ? "" : "（" + v.device() + " 剩余 " + deviceRemaining(s, v.device()) + "）")
                    .append('\n');
        }
        return sb.toString();
    }

    private static int deviceRemaining(Kernel.Snapshot s, String deviceName) {
        for (Kernel.DevView d : s.deviceViews()) {
            if (d.name().equals(deviceName)) {
                return d.remaining();
            }
        }
        return 0;
    }

    private static String formatDevices(Kernel.Snapshot s) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%-5s %-7s %-9s %s%n", "设备", "状态", "占用进程", "剩余"));
        for (Kernel.DevView d : s.deviceViews()) {
            sb.append(String.format("%-5s %-7s %-9s %s%n",
                    d.name(), d.owner() < 0 ? "空闲" : "占用",
                    d.owner() < 0 ? "—" : "P" + d.owner(),
                    d.owner() < 0 ? "—" : d.remaining() + " 单位"));
        }
        for (Kernel.DevWaitView w : s.deviceWaitViews()) {
            sb.append(String.format("等待队列 %s：%s（共 %d 个，忙 %d）%n",
                    w.type(), w.waiting().isEmpty() ? "无" : formatIds(w.waiting()), w.total(), w.busy()));
        }
        return sb.toString();
    }

    private static String fitLabel(MemoryManager.Fit fit) {
        return switch (fit) {
            case FIRST -> "首次适应 (First Fit)";
            case NEXT -> "下次适应 (Next Fit)";
            case BEST -> "最佳适配 (Best Fit)";
        };
    }

    private static String formatMemory(Kernel.Snapshot s) {
        StringBuilder sb = new StringBuilder();
        sb.append("用户区 512 字节，空闲 ").append(s.memoryFree())
                .append(" 字节（").append(fitLabel(s.memoryFit())).append("）\n");
        for (MemoryManager.Partition p : s.memoryPartitions()) {
            sb.append("  ").append(p).append('\n');
        }
        return sb.toString();
    }

    private static String formatDisk(Kernel.Snapshot s) {
        return "当前位置：" + s.location() + "\n当前分区：" + s.partitionBlockCount()
                + " 块，物理起点 " + s.partitionFirstBlock() + "\n" + String.format("""
                        已用盘块：%d
                        空闲盘块：%d
                        数据区起始盘块：%d
                        根目录盘块：%d
                        FAT 盘块：%d~%d
                        """,
                s.usedBlocks(), s.freeBlocks(), DiskLayout.FIRST_DATA_BLOCK, DiskLayout.ROOT_BLOCK,
                DiskLayout.FAT_START_BLOCK, DiskLayout.FAT_START_BLOCK + DiskLayout.FAT_BLOCKS - 1);
    }

    private static String formatPcbs(Kernel.Snapshot s) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%-4s %-12s %-6s %-10s %-4s %-4s %-5s %-10s%n",
                "PID", "名称", "状态", "阻塞原因", "x", "PC", "片余", "内存"));
        for (Kernel.PcbView p : s.pcbs()) {
            sb.append(String.format("%-4d %-12s %-7s %-11s %-5d %-5d %-6d %-11s%n",
                    p.pid(), p.name(), p.state(), p.blockReason(), p.ax(), p.pc(), p.timeSliceLeft(),
                    p.memSize() == 0 ? "—" : p.memBase() + "+" + p.memSize()));
        }
        return sb.toString();
    }

    // ==================================================================
    // 自绘面板
    // ==================================================================

    /** 通用自绘面板：内存条 / 磁盘位图。 */
    static class DrawPanel extends JPanel {
        private int[] owners = new int[0];
        private int[] fat = new int[0];

        DrawPanel() {
            setBackground(Color.WHITE);
            setPreferredSize(new Dimension(300, 180));
        }

        void setOwners(int[] o) {
            this.owners = o;
        }

        void setFat(int[] f) {
            this.fat = f;
        }

        @Override
        protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            if (fat.length > 0) {
                paintDisk(g);
            } else if (owners.length > 0) {
                paintMemory(g);
            }
        }

        private void paintMemory(Graphics2D g) {
            int w = getWidth() - 20;
            int h = Math.max(10, Math.min(44, getHeight() - 110));
            int x0 = 10;
            int y0 = 30;
            int n = owners.length;
            for (int i = 0; i < n; i++) {
                int x = x0 + (int) Math.round((double) i * w / n);
                int x2 = x0 + (int) Math.round((double) (i + 1) * w / n);
                g.setColor(owners[i] < 0 ? new Color(0xE8E8E8) : colorFor(owners[i]));
                g.fillRect(x, y0, Math.max(1, x2 - x), h);
            }
            g.setColor(Color.DARK_GRAY);
            g.drawRect(x0, y0, w, h);
            g.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            g.drawString("0", x0, y0 + h + 14);
            g.drawString("512 字节", x0 + w - 52, y0 + h + 14);

            // 图例
            int y = y0 + h + 30;
            java.util.Set<Integer> labels = new java.util.LinkedHashSet<>();
            labels.add(-1);
            for (int owner : owners) if (owner >= 0) labels.add(owner);
            int columns = Math.max(1, w / 55);
            int index = 0;
            for (int pid : labels) {
                int lx = x0 + index % columns * 55;
                int ly = y + index / columns * 18;
                g.setColor(pid < 0 ? new Color(0xE8E8E8) : colorFor(pid));
                g.fillRect(lx, ly, 12, 12);
                g.setColor(Color.DARK_GRAY);
                g.drawRect(lx, ly, 12, 12);
                g.drawString(pid < 0 ? "空闲" : "P" + pid, lx + 15, ly + 11);
                index++;
            }
        }

        private void paintDisk(Graphics2D g) {
            int cols = 16;
            int cell = Math.max(1, Math.min((getWidth() - 20) / cols, (getHeight() - 80) / cols));
            int x0 = 10;
            int y0 = 26;
            for (int i = 0; i < fat.length; i++) {
                int r = i / cols;
                int cIdx = i % cols;
                int x = x0 + cIdx * cell;
                int y = y0 + r * cell;
                g.setColor(colorForBlock(i, fat[i]));
                g.fillRect(x, y, cell - 1, cell - 1);
                g.setColor(new Color(0xDDDDDD));
                g.drawRect(x, y, cell - 1, cell - 1);
            }
            g.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            g.setColor(Color.DARK_GRAY);
            int y = y0 + 16 * cell + 14;
            g.drawString("■ 保留/分区外 ■ 已分配", x0, y);
            g.drawString("□ 空闲      ■ 坏块", x0, y + 16);
        }

        private static Color colorForBlock(int index, int fatValue) {
            if (fatValue == DiskLayout.FAT_RESERVED) {
                return new Color(0x555555);
            }
            if (fatValue == DiskLayout.FAT_BAD) {
                return new Color(0xCC3333);
            }
            if (fatValue == DiskLayout.FAT_FREE) {
                return new Color(0xF2F2F2);
            }
            // 已分配：按块号做色相区分，便于肉眼看出链
            return Color.getHSBColor((index * 0.0618f) % 1f, 0.55f, 0.92f);
        }

        private static Color colorFor(int pid) {
            return Color.getHSBColor((pid * 0.157f) % 1f, 0.55f, 0.95f);
        }
    }

    /** 供 App 绑定：把汇编编辑器里的源码编译后保存为 .e 文件。 */
    public void compileAndSave(String path, String source) {
        Assembler.Result r = kernel.assembleAndSave(path, source);
        if (r.ok()) {
            appendLog("汇编成功：" + path + "，" + r.code().length + " 字节");
            appendLog(String.join("\n", r.listing()));
        } else {
            appendLog("汇编失败：\n" + String.join("\n", r.errors()));
        }
    }
}
