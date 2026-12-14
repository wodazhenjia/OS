package cn.edu.scau.os.instruction;

/**
 * 单字节指令编码定义（全部 5 类指令各占 1 字节）：
 * <ul>
 *   <li>{@code 0x00~0x63}（0~99）：赋值指令 {@code x=?}，数值直接作为立即数；</li>
 *   <li>{@code 0x64 / 0x65 / 0x66}：自增 {@code x++}、自减 {@code x--}、结束 {@code end}；</li>
 *   <li>{@code 0x80~0x89 / 0x90~0x99 / 0xA0~0xA9}：申请 A/B/C 设备（高 4 位表设备类型，低 4 位存时长 0~9）。</li>
 * </ul>
 */
public final class Opcode {
    private Opcode() { }
    /** 赋值立即数上限（0~99）。 */
    public static final int OPERAND_MASK = 99;
    /** 赋值指令基准码（实际编码即立即数 0x00~0x63）。 */
    public static final int OP_ASSIGN = 0;
    /** x++ 指令码。 */
    public static final int OP_INC = 0x64;
    /** x-- 指令码。 */
    public static final int OP_DEC = 0x65;
    /** end 程序结束指令码。 */
    public static final int OP_END = 0x66;
    /** A 设备申请高半字节（低 4 位为时间 0~9，如 !A3 = 0x83）。 */
    public static final int OP_DEV_A = 0x80;
    /** B 设备申请高半字节（低 4 位为时间 0~9）。 */
    public static final int OP_DEV_B = 0x90;
    /** C 设备申请高半字节（低 4 位为时间 0~9）。 */
    public static final int OP_DEV_C = 0xA0;

    /** 判断字节是否为合法的单字节指令编码；未定义保留字节返回 false。 */
    public static boolean isLegalSingleByte(int b) {
        b &= 0xFF;
        return b <= OP_END || isDevice(b);
    }

    /** 判断字节是否为合法设备指令（高 4 位为 A/B/C 且低 4 位时长在 0~9 内）。 */
    public static boolean isDevice(int b) {
        b &= 0xFF;
        int type = b & 0xF0;
        return (type == OP_DEV_A || type == OP_DEV_B || type == OP_DEV_C) && (b & 15) <= 9;
    }

    /** 提取操作数：设备指令取低 4 位时长（0~9），赋值指令取整字节立即数（0~99）。 */
    public static int operand(int b) { return isDevice(b) ? b & 15 : b & 0xFF; }
    public static String deviceName(int b) {
        return switch (b & 0xF0) {
            case OP_DEV_A -> "A";
            case OP_DEV_B -> "B";
            case OP_DEV_C -> "C";
            default -> "?";
        };
    }
    public static int deviceOpcode(String type) {
        return switch (type.toUpperCase(java.util.Locale.ROOT)) {
            case "A" -> OP_DEV_A;
            case "B" -> OP_DEV_B;
            case "C" -> OP_DEV_C;
            default -> throw new IllegalArgumentException("未知设备类型：" + type);
        };
    }
    public static String mnemonic(int b) {
        b &= 0xFF;
        if (b <= OPERAND_MASK) return "x=" + b;
        if (isDevice(b)) return "!" + deviceName(b) + operand(b);
        return switch (b) {
            case OP_INC -> "x++";
            case OP_DEC -> "x--";
            case OP_END -> "end";
            default -> "非法指令";
        };
    }
}
