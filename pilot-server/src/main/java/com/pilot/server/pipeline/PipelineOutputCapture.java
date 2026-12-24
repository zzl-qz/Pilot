package com.pilot.server.pipeline;

import java.io.ByteArrayOutputStream;

import com.pilot.core.exec.ProcessSupport;

/**
 * 命令的输出再长也得一直读，否则管道满了进程会卡住。
 * 只留开头和末尾，方便同时看到启动信息和最后的报错。
 */
class PipelineOutputCapture {

    private static final int HEAD_OUTPUT_BYTES = 64 * 1024; // 开头完整保留字节上限
    private static final int TAIL_OUTPUT_BYTES = 128 * 1024; // 尾部环形保留字节上限

    private final ByteArrayOutputStream headBytes = new ByteArrayOutputStream(8_192); // 开头输出缓存
    private final byte[] ring = new byte[TAIL_OUTPUT_BYTES]; // 尾部环形字节缓冲
    private int ringCursor; // 环形写入游标
    private int ringFilled; // 环形已填充有效字节数
    private long skipped; // 中间被覆盖省略的字节总数

    /** 开头存满后固定下来，后面的输出循环覆盖，只留最新一段。 */
    synchronized void write(byte[] buf, int count) {
        int pos = 0;
        if (headBytes.size() < HEAD_OUTPUT_BYTES) {
            pos = Math.min(count, HEAD_OUTPUT_BYTES - headBytes.size());
            headBytes.write(buf, 0, pos);
        }
        // 当前这块数据可能横跨头尾，接着刚才没写完的位置继续。
        while (pos < count) {
            if (ringFilled < TAIL_OUTPUT_BYTES) {
                ringFilled++;
            } else {
                // 每覆盖一个旧字节才算少显示一个，刚写满时还没有损失。
                skipped++;
            }
            ring[ringCursor] = buf[pos++];
            ringCursor = (ringCursor + 1) % TAIL_OUTPUT_BYTES;
        }
    }

    /** 从最早保留的尾部字节开始拼，绕过数组末端后再接上前半段。 */
    synchronized String render() {
        String prefix = ProcessSupport.decode(headBytes.toByteArray());
        if (ringFilled == 0) {
            return prefix;
        }
        byte[] tail = new byte[ringFilled];
        int oldest = ringFilled == TAIL_OUTPUT_BYTES ? ringCursor : 0;
        int firstSpan = Math.min(ringFilled, TAIL_OUTPUT_BYTES - oldest);
        System.arraycopy(ring, oldest, tail, 0, firstSpan);
        System.arraycopy(ring, 0, tail, firstSpan, ringFilled - firstSpan);
        String suffix = ProcessSupport.decode(tail);
        return skipped <= 0 ? prefix + suffix : prefix + "\n…（已省略中间 " + skipped + " 字节输出，保留完整开头与结尾）…\n" + suffix;
    }
}
