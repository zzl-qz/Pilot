package com.pilot.server.pipeline;

import java.io.ByteArrayOutputStream;

import com.pilot.core.exec.ProcessSupport;

/** 流水线本地命令的有界头尾环形捕获缓冲：避免大输出管道死锁与 OOM，同时保留开头与结尾错误栈。 */
final class PipelineOutputCapture {
    private static final int HEAD_OUTPUT_BYTES = 64 * 1024;
    private static final int TAIL_OUTPUT_BYTES = 128 * 1024;

    private final ByteArrayOutputStream headBytes = new ByteArrayOutputStream(8_192);
    private final byte[] ring = new byte[TAIL_OUTPUT_BYTES];
    private int ringCursor;
    private int ringFilled;
    private long skipped;

    synchronized void write(byte[] buf, int count) {
        int pos = 0;
        if (headBytes.size() < HEAD_OUTPUT_BYTES) {
            pos = Math.min(count, HEAD_OUTPUT_BYTES - headBytes.size());
            headBytes.write(buf, 0, pos);
        }
        while (pos < count) {
            if (ringFilled < TAIL_OUTPUT_BYTES) {
                ringFilled++;
            } else {
                skipped++;
            }
            ring[ringCursor] = buf[pos++];
            ringCursor = (ringCursor + 1) % TAIL_OUTPUT_BYTES;
        }
    }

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
