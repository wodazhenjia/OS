package cn.edu.scau.os;

import cn.edu.scau.os.app.SafeBoot;
import cn.edu.scau.os.disk.DiskLayout;
import cn.edu.scau.os.disk.FileSystem;
import cn.edu.scau.os.disk.PartitionManager;
import cn.edu.scau.os.disk.VirtualDisk;
import cn.edu.scau.os.kernel.Kernel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Properties;

/** 所有磁盘位于临时目录，验证命令语义、跨分区隔离、失败回滚和重启。 */
public final class FileCommandRegressionTest {
    private static Path temporary;
    private static int sequence, assertions;
    public static void main(String[] args) throws Exception {
        temporary = Files.createTempDirectory("simos-file-commands-");
        paths(); moves(); partitions(); partitionFailures(); recovery(); changeAttributes(); multilineCommands();
        System.out.println("File command regression passed: " + assertions + " assertions, 7 groups");
    }
    private static void check(boolean value, String message) {
        assertions++;
        if (!value) throw new AssertionError(message);
    }
    private static void rejects(Runnable operation, String message) {
        assertions++;
        try { operation.run(); } catch (RuntimeException expected) { return; }
        throw new AssertionError(message);
    }
    private static Kernel kernel() {
        Kernel k = new Kernel(temporary.resolve("kernel-" + sequence++ + ".img"));
        k.boot(42); k.setAutoArrivals(false); return k;
    }
    private static String ok(Kernel k, String command) {
        Kernel.CommandResult result = k.exec(command);
        check(result.ok(), command + ": " + result.message()); return result.message();
    }
    private static void bad(Kernel k, String command) { check(!k.exec(command).ok(), "Should reject: " + command); }
    private static void paths() {
        Kernel k = kernel();
        ok(k, "mkdir /wrk"); ok(k, "chdir /wrk");
        check(k.location().equals("main:/wrk"), "Current directory changes");
        check(ok(k, "chdir").contains("main:/wrk"), "No-argument chdir shows current directory");
        ok(k, "mkdir sub"); ok(k, "cd sub"); ok(k, "create a 中文内容");
        check(k.fs().readText(k.fs().require("/wrk/sub/a")).equals("中文内容"), "Relative create");
        check(ok(k, "type .\\a").contains("中文内容"), "Backslash and dot paths");
        ok(k, "copy a ../b"); ok(k, "change ../b ro");
        check(k.fs().require("/wrk/b").isReadonly(), "Relative copy/change");
        bad(k, "delete ../b"); ok(k, "change ../b normal"); ok(k, "delete ../b");
        bad(k, "chdir a"); bad(k, "chdir missing"); bad(k, "chdir /../../"); bad(k, "chdir sub extra");
        check(k.location().equals("main:/wrk/sub"), "Failed chdir leaves location unchanged");
        bad(k, "deldir .."); bad(k, "rmdir .");
        check(k.fs().resolve("/wrk/sub/a") != null, "Cannot delete working directory or ancestor");
        check(!ok(k, "dir").contains("[D] wrk"), "dir starts at working directory");
        ok(k, "create p.e x=2|x++|end"); ok(k, "run p.e");
        for (int i = 0; i < 12; i++) k.cpu().cycle();
        check(k.results().stream().anyMatch(s -> s.contains("x = 3")), "Relative run executes program");
        ok(k, "chdir .."); ok(k, "chdir /");
        bad(k, "chdir .."); check(k.location().equals("main:/"), "Cannot climb above root");
        ok(k, "deldir /wrk"); k.fs().validate();
    }
    private static void moves() throws Exception {
        Kernel k = kernel(); ok(k, "mkdir /wrk");
        ok(k, "create /wrk/abc " + "中".repeat(50));
        int start = k.fs().require("/wrk/abc").startBlock(), used = k.fs().usedBlocks();
        ok(k, "move /wrk/abc /dd");
        check(k.fs().resolve("/wrk/abc") == null, "Source entry removed");
        check(k.fs().require("/dd/abc").startBlock() == start && k.fs().usedBlocks() == used, "Move reuses data chain");
        check(k.fs().readText(k.fs().require("/dd/abc")).equals("中".repeat(50)), "Multiblock content retained");
        ok(k, "move /dd/abc /dd/new");
        ok(k, "change /dd/new ro"); bad(k, "move /dd/new /wrk"); ok(k, "change /dd/new normal");
        ok(k, "create /wrk/new exists");
        byte[] before = Files.readAllBytes(k.disk().file());
        bad(k, "move /dd/new /wrk/new"); bad(k, "move /dd/new /bad/abc"); bad(k, "move /dd/new /dd/long");
        check(Arrays.equals(before, Files.readAllBytes(k.disk().file())), "Rejected moves do not modify disk");
        ok(k, "mkdir /wrk/sub"); ok(k, "chdir /wrk/sub");
        ok(k, "move /wrk /dd/ren");
        check(k.location().equals("main:/dd/ren/sub"), "Moving ancestor rebases current directory");
        bad(k, "move /dd /dd/ren/sub"); bad(k, "move / /dd");
        ok(k, "create a value"); check(k.fs().resolve("/dd/ren/sub/a") != null, "Relative paths work after directory move");
        k.fs().validate();
        Kernel reloaded = new Kernel(k.disk().file()); reloaded.boot(42);
        check(ok(reloaded, "type /dd/ren/sub/a").contains("value"), "Directory move survives reopening disk");

        // 满根目录里重命名不应额外申请槽位或盘块。
        FileSystem fs = new FileSystem(new VirtualDisk(temporary.resolve("full-root.img"))); fs.format();
        for (int i = 0; i < 8; i++) fs.createFile("/f" + i, 4, new byte[]{(byte) i});
        fs.move("/f0", "/ren"); check(fs.require("/ren").length() == 1, "Rename in full root succeeds");
        rejects(() -> fs.createDirectory("/ren/sub"), "File cannot be used as parent directory");
        fs.validate();

        FileSystem full = new FileSystem(new VirtualDisk(temporary.resolve("move-full.img"))); full.format();
        full.createDirectory("/dst"); full.createFile("/src", 4, new byte[]{7});
        for (int i = 0; i < 8; i++) full.createFile("/dst/f" + i, 4, new byte[]{(byte) i});
        full.createFile("/pad", 4, new byte[(251 - full.usedBlocks()) * 64]);
        byte[] saved = Files.readAllBytes(full.disk().file());
        rejects(() -> full.move("/src", "/dst"), "Full target directory cannot expand on full disk");
        check(Arrays.equals(saved, Files.readAllBytes(full.disk().file())), "Failed move rolls back directory and FAT");
        check(full.require("/src").length() == 1, "Source survives failed move"); full.validate();
    }
    private static void partitions() throws Exception {
        Kernel k = kernel();
        ok(k, "create /sav keep-main"); byte[] original = k.fs().readAll(k.fs().require("/sav"));
        ok(k, "fdisk create data 64");
        check(k.disk().blockCount() == 192 && k.disk().firstBlock() == 0, "Main shrinks within physical disk");
        check(Files.size(k.disk().file()) == 16384, "Physical disk stays exactly 256 blocks");
        check(ok(k, "fdk list").contains("192-255"), "Alias displays real partition extent");
        ok(k, "create /aa/run.e x=9|end"); ok(k, "run /aa/run.e"); bad(k, "fdisk use data");
        for (int i = 0; i < 10; i++) k.cpu().cycle();
        ok(k, "chdir /aa"); ok(k, "fdisk use DATA");
        check(k.location().equals("data:/") && k.disk().firstBlock() == 192, "Partition switch resets working directory");
        bad(k, "type /sav"); ok(k, "mkdir /aa"); ok(k, "create /aa/txt isolated");
        Kernel restarted = new Kernel(k.disk().file()); restarted.boot(42); restarted.setAutoArrivals(false);
        check(restarted.location().equals("data:/"), "Active partition persists across restart");
        check(ok(restarted, "type /aa/txt").contains("isolated"), "Partition content persists");
        ok(restarted, "format"); bad(restarted, "type /aa/txt");
        ok(restarted, "fdisk use main");
        check(Arrays.equals(original, restarted.fs().readAll(restarted.fs().require("/sav"))), "Formatting data leaves main intact");
        bad(restarted, "fdisk delete main"); ok(restarted, "fdisk delete data"); bad(restarted, "fdisk use data");
        ok(restarted, "fdisk create tiny 6"); ok(restarted, "fdisk use tiny");
        ok(restarted, "create /one " + "x".repeat(64));
        byte[] full = Files.readAllBytes(restarted.disk().file()); bad(restarted, "create /two y");
        check(Arrays.equals(full, Files.readAllBytes(restarted.disk().file())), "Partition full rollback preserves whole disk");
        rejects(() -> restarted.disk().readBlock(6), "Cannot access next partition through logical block number");
        restarted.fs().validate(); ok(restarted, "fdisk delete main");
        ok(restarted, "fdisk create other 32"); ok(restarted, "fdisk use other");
        check(restarted.disk().firstBlock() == 0 && restarted.disk().blockCount() == 32, "Deleted extents can be reused");
        bad(restarted, "fdisk create bad 5"); bad(restarted, "fdisk create bad 257");
        bad(restarted, "fdisk create other 32"); bad(restarted, "fdisk create ../evil 6");
        bad(restarted, "fdisk use absent"); bad(restarted, "fdisk create x nope"); bad(restarted, "fdisk delete");
        check(Kernel.isDestructiveCommand("fdisk delete main") && Kernel.isDestructiveCommand("FDK DELETE main"), "Partition deletion asks for confirmation");
        check(!Kernel.isDestructiveCommand("fdisk create data 64") && !Kernel.isDestructiveCommand("deldir .."), "Safe and relative commands do not throw in confirmation check");
        restarted.fs().validate();
    }
    private static void partitionFailures() throws Exception {
        Kernel k = kernel(); ok(k, "create /big " + "x".repeat(2000));
        byte[] before = Files.readAllBytes(k.disk().file());
        bad(k, "fdisk create huge 230");
        check(Arrays.equals(before, Files.readAllBytes(k.disk().file())) && k.disk().blockCount() == 256, "Used tail cannot be partitioned");
        check(!Files.exists(PartitionManager.tablePath(k.disk().file())), "Failure does not introduce partition table");

        Kernel brokenTarget = kernel(); ok(brokenTarget, "fdisk create data 64");
        Path targetTable = PartitionManager.tablePath(brokenTarget.disk().file());
        byte[] originalTable = Files.readAllBytes(targetTable);
        byte[] brokenImage = Files.readAllBytes(brokenTarget.disk().file());
        brokenImage[192 * 64] = 0; // 破坏非当前分区的系统FAT标记。
        Files.write(brokenTarget.disk().file(), brokenImage);
        bad(brokenTarget, "fdisk use data");
        check(brokenTarget.location().equals("main:/") && brokenTarget.disk().blockCount() == 192, "Failed switch keeps current partition");
        check(Arrays.equals(originalTable, Files.readAllBytes(targetTable))
                && Arrays.equals(brokenImage, Files.readAllBytes(brokenTarget.disk().file())), "Failed switch preserves table and disk");
        brokenTarget.fs().validate();

        // 注入新分区初始化的写入故障，确保物理磁盘、视图与FAT一起恢复。
        VirtualDisk disk = new VirtualDisk(temporary.resolve("write-fault.img")) {
            boolean failed;
            @Override public void writeBlock(int block, byte[] data) {
                if (firstBlock() > 0 && !failed) { failed = true; throw new IllegalStateException("injected write failure"); }
                super.writeBlock(block, data);
            }
        };
        FileSystem fs = new FileSystem(disk); fs.format(); fs.createFile("/a", 4, new byte[]{42});
        PartitionManager manager = new PartitionManager(disk, fs); manager.load();
        byte[] saved = Files.readAllBytes(disk.file());
        rejects(() -> manager.create("data", 64), "Injected partition write failure");
        check(Arrays.equals(saved, Files.readAllBytes(disk.file())) && disk.blockCount() == 256, "Failed create restores original disk and view"); fs.validate();

        // 分区表写入失败（目标是非空目录）不能留下半次划分。
        Path table = PartitionManager.tablePath(disk.file()); Files.createDirectory(table); Files.writeString(table.resolve("block"), "occupied");
        rejects(() -> manager.create("data", 64), "Partition table cannot be saved");
        check(Arrays.equals(saved, Files.readAllBytes(disk.file())) && fs.readAll(fs.require("/a"))[0] == 42, "Metadata failure rolls back data");

        Kernel corrupt = kernel(); ok(corrupt, "fdisk create data 64");
        Path metadata = PartitionManager.tablePath(corrupt.disk().file()); Properties properties = new Properties();
        try (var input = Files.newInputStream(metadata)) { properties.load(input); }
        properties.setProperty("partition.1", "data,0,64");
        try (var output = Files.newOutputStream(metadata)) { properties.store(output, "overlap"); }
        byte[] image = Files.readAllBytes(corrupt.disk().file()), invalidTable = Files.readAllBytes(metadata);
        rejects(() -> new Kernel(corrupt.disk().file()).boot(42), "Overlapping partition table rejected");
        check(Arrays.equals(image, Files.readAllBytes(corrupt.disk().file())) && Arrays.equals(invalidTable, Files.readAllBytes(metadata)), "Bad metadata is never silently reformatted");
    }
    private static void recovery() throws Exception {
        Kernel k = kernel(); ok(k, "fdisk create data 64"); ok(k, "fdisk use data"); ok(k, "create /sav retained-in-backup");
        byte[] image = Files.readAllBytes(k.disk().file());
        byte[] table = Files.readAllBytes(PartitionManager.tablePath(k.disk().file()));
        SafeBoot.Recovery recovered = SafeBoot.recover(k.disk().file(), Instant.parse("2026-11-22T00:00:00Z"));
        check(Arrays.equals(image, Files.readAllBytes(recovered.backup())), "Recovery preserves whole partitioned disk");
        check(Arrays.equals(table, Files.readAllBytes(PartitionManager.tablePath(recovered.backup()))), "Recovery preserves matching partition table");
        check(recovered.kernel().location().equals("main:/") && recovered.kernel().disk().blockCount() == 256, "Recovery creates standalone default disk");
        recovered.kernel().fs().validate();
        Kernel backup = new Kernel(recovered.backup()); backup.boot(42);
        check(ok(backup, "type /sav").contains("retained-in-backup"), "Recovered backup can be mounted with its table");

        Kernel missingImage = kernel(); ok(missingImage, "fdisk create data 64");
        Path orphanedTable = PartitionManager.tablePath(missingImage.disk().file());
        byte[] orphanedBytes = Files.readAllBytes(orphanedTable);
        Files.delete(missingImage.disk().file());
        rejects(() -> new Kernel(missingImage.disk().file()).boot(42), "Orphaned partition table requires explicit recovery");
        SafeBoot.Recovery fresh = SafeBoot.recover(missingImage.disk().file(), Instant.parse("2026-11-22T00:00:00Z"));
        check(Files.exists(fresh.backup()) && Arrays.equals(orphanedBytes, Files.readAllBytes(fresh.backup())), "Missing-image recovery backs up surviving metadata");
        check(!Files.exists(orphanedTable) && fresh.kernel().location().equals("main:/"), "Missing-image recovery creates usable standalone disk");
        fresh.kernel().fs().validate();
    }
    private static void changeAttributes() {
        Kernel k = kernel();
        ok(k, "create /aa/tst data");

        for (String roFlag : new String[]{"r", "ro", "readonly", "read-only", "1", "RO", "ReadOnly"}) {
            String msg = ok(k, "change /aa/tst " + roFlag);
            check(k.fs().require("/aa/tst").isReadonly(), "Readonly set by " + roFlag);
            check(k.fs().require("/aa/tst").attrText().equals("ro"), "Readonly attrText is non-Chinese");
            check(msg.contains("ro") && !msg.contains("只读"), "Change output avoids Chinese attribute: " + msg);
            bad(k, "delete /aa/tst");
        }
        for (String sysFlag : new String[]{"s", "sys", "system", "2", "SYS"}) {
            String msg = ok(k, "change /aa/tst " + sysFlag);
            check(k.fs().require("/aa/tst").isSystem() && !k.fs().require("/aa/tst").isReadonly(), "System set by " + sysFlag);
            check(k.fs().require("/aa/tst").attrText().equals("sys"), "System attrText is non-Chinese");
            check(msg.contains("sys") && !msg.contains("系统"), "System output avoids Chinese attribute: " + msg);
        }
        for (String combo : new String[]{"rs", "ro+sys", "ro|sys", "3", "SYS+RO"}) {
            String msg = ok(k, "change /aa/tst " + combo);
            check(k.fs().require("/aa/tst").isReadonly() && k.fs().require("/aa/tst").isSystem(), "Combined attr set by " + combo);
            check(k.fs().require("/aa/tst").attrText().equals("ro|sys"), "Combined attrText is ro|sys");
            check(msg.contains("ro|sys"), "Combined output shows ro|sys");
        }
        for (String normFlag : new String[]{"n", "rw", "normal", "4", "NORMAL", "RW"}) {
            String msg = ok(k, "change /aa/tst " + normFlag);
            check(!k.fs().require("/aa/tst").isReadonly() && !k.fs().require("/aa/tst").isSystem(), "Normal set by " + normFlag);
            check(k.fs().require("/aa/tst").attrText().equals("normal"), "Normal attrText is non-Chinese");
            check(msg.contains("normal") && !msg.contains("普通"), "Normal output avoids Chinese attribute: " + msg);
        }

        // 目录属性保留且以非中文表示。
        ok(k, "change /aa ro");
        check(k.fs().require("/aa").isDirectory() && k.fs().require("/aa").isReadonly(), "Directory readonly set");
        check(k.fs().require("/aa").attrText().equals("dir|ro"), "Directory readonly attrText");
        check(ok(k, "dir /aa").contains("[dir|ro]"), "dir displays non-Chinese directory attribute");
        ok(k, "change /aa normal");
        check(k.fs().require("/aa").isDirectory() && !k.fs().require("/aa").isReadonly(), "Directory restored");
        check(k.fs().require("/aa").attrText().equals("dir"), "Directory normal attrText");

        // 拒绝中文属性参数及非法参数。
        bad(k, "change /aa/tst 只读");
        bad(k, "change /aa/tst 系统");
        bad(k, "change /aa/tst 普通");
        bad(k, "change /aa/tst");
        bad(k, "change /aa/tst ro extra");
        bad(k, "change /aa/tst 9");
        bad(k, "change /aa/tst unknown");
        check(!Kernel.helpText().contains("普通/只读/系统"), "Help text does not express change attributes in Chinese");
        ok(k, "delete /aa/tst");
        k.fs().validate();
    }
    private static void multilineCommands() {
        check(Kernel.parseCommands(null).isEmpty() && Kernel.parseCommands("  \n\r\n \t ").isEmpty(), "Blank scripts parse empty");
        check(Kernel.parseCommands("  mkdir /wrk \r\n\n  chdir /wrk \r create a hi ").equals(
                java.util.List.of("mkdir /wrk", "chdir /wrk", "create a hi")), "parseCommands handles LF/CRLF/CR and blank lines");

        Kernel k = kernel();
        Kernel.CommandResult batch = k.exec("""
                mkdir /wrk

                chdir /wrk
                create a hello world
                change a ro
                dir
                """);
        check(batch.ok(), "All-valid multiline script succeeds: " + batch.message());
        check(k.location().equals("main:/wrk"), "Multiline chdir persists");
        check(k.fs().require("/wrk/a").isReadonly(), "Multiline change applies sequentially");
        check(batch.message().contains("$ mkdir /wrk") && batch.message().contains("(11B, ro,"), "Multiline output records each command and attribute");

        // 中间某条命令失败时继续顺序执行后续命令，并准确标记每条结果。
        var steps = k.execBatch("delete a\r\nchange a normal\r\ndelete a\r\nchdir /\r\nrmdir /wrk");
        check(steps.size() == 5, "Batch executes all 5 commands");
        check(!steps.get(0).result().ok(), "Readonly delete fails");
        check(steps.get(1).result().ok() && steps.get(2).result().ok()
                && steps.get(3).result().ok() && steps.get(4).result().ok(), "Subsequent commands continue sequentially");
        check(k.fs().resolve("/wrk") == null && k.location().equals("main:/"), "Sequential cleanup completed");

        Kernel.CommandResult partial = k.exec("mkdir /m1\nunknowncmd\ncreate /m1/x ok");
        check(!partial.ok(), "Multiline exec reports false when any command fails");
        check(k.fs().readText(k.fs().require("/m1/x")).equals("ok"), "Commands after failure still execute in order");
        check(partial.message().contains("[失败]"), "Multiline output marks failed step");

        // 注释排除：整行与空白后的行尾 # / // 注释自动忽略；非空白后的 # / // 保留原样。
        check(Kernel.parseCommands("# 整行注释\n   // 另一条注释\n\t").isEmpty(), "Comment-only script parses empty");
        check(Kernel.parseCommands("""
                # 演示脚本头注释
                mkdir /cmt                     # 建目录
                create /cmt/a hello world   // 写普通文本
                create /cmt/b https://a.b/c # 保留网址中的 //
                create /cmt/c C#   // 保留 C# 中的 #
                \u00A0\u00A0type /cmt/a\u00A0# 兼容 PDF 不换行空格
                // 尾部整行注释
                """).equals(java.util.List.of(
                "mkdir /cmt",
                "create /cmt/a hello world",
                "create /cmt/b https://a.b/c",
                "create /cmt/c C#",
                "type /cmt/a")), "parseCommands strips # and // comments while preserving embedded tokens");

        Kernel.CommandResult commented = k.exec("""
                # 连续复制演示命令块
                mkdir /dd/cmt                  # 建目录
                create /dd/cmt/a abc           # 建文本文件
                copy /dd/cmt/a /dd/cmt/b       // 拷贝文件
                create /dd/cmt/u https://x.y/z # 保留 URL
                create /dd/cmt/l C#            // 保留语言名
                type /dd/cmt/b                 # 回读 abc
                """);
        check(commented.ok(), "Commented multiline demo executes cleanly: " + commented.message());
        check(k.fs().readText(k.fs().require("/dd/cmt/a")).equals("abc"), "Inline comment stripped from file content");
        check(k.fs().readText(k.fs().require("/dd/cmt/b")).equals("abc"), "Copy with inline comment succeeds");
        check(k.fs().readText(k.fs().require("/dd/cmt/u")).equals("https://x.y/z"), "URL // preserved inside content");
        check(k.fs().readText(k.fs().require("/dd/cmt/l")).equals("C#"), "Embedded # preserved inside content");
        var commentedBatch = k.execBatch(java.util.List.of("# skip", "delete /dd/cmt/a # 清理", "deldir /dd/cmt // 收尾"));
        check(commentedBatch.size() == 2 && commentedBatch.get(0).result().ok() && commentedBatch.get(1).result().ok(),
                "execBatch(List) also strips whole-line and inline comments");
        check(k.fs().resolve("/dd/cmt") == null, "Commented batch cleanup succeeded");

        // 多行中的危险命令检测（被注释的危险命令不应误报，带尾注的危险命令仍须拦截）。
        check(!Kernel.isDestructiveCommand("# format\n// fdisk delete data\n  # deldir /"), "Commented destructive commands are ignored");
        check(Kernel.isDestructiveCommand("format # 格式化当前分区"), "Destructive command with inline comment still detected");
        check(Kernel.isDestructiveCommand("mkdir /a\nformat\ncreate /b hi"), "Detects format in multiline script");
        check(Kernel.isDestructiveCommand("mkdir /a\r\nfdisk delete data"), "Detects fdisk delete in multiline script");
        check(Kernel.isDestructiveCommand("dir\ndeldir /"), "Detects deldir / in multiline script");
        check(!Kernel.isDestructiveCommand("mkdir /a\ncreate /a/b hi\nchange /a/b ro"), "Safe multiline script is non-destructive");
        check(Kernel.destructiveDetail("mkdir /a\nformat").contains("format"), "Multiline destructive detail targets destructive line");
        k.fs().validate();
    }
}
