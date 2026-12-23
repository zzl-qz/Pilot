package com.pilot.core.http;

import com.pilot.kit.util.Checks;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/**
 * 带字节上限、线程中断感知与进度上报的受限 HTTP 响应体流
 */
class BoundedBodyInputStream extends FilterInputStream {

    private final BoundedHttp.Exchange exchange; // 所属受限 HTTP 会话
    private final int limit; // 允许读取的最大字节数
    private long received; // 已累计读取的字节数

    BoundedBodyInputStream(InputStream in, BoundedHttp.Exchange exchange, int limit) {
        super(in);
        this.exchange = exchange;
        this.limit = limit;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) == -1 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) {
            return 0;
        }
        if (Thread.currentThread().isInterrupted()) {
            exchange.abortForCancel();
        }
        exchange.checkFailure();

        int count;
        try {
            count = in.read(bytes, offset, (int) Math.min(length, limit - received + 1));
        } catch (IOException e) {
            exchange.checkFailure();
            throw e;
        }

        exchange.checkFailure();
        if (count > 0) {
            received += count;
            if (exchange.tracksByteProgress()) {
                exchange.progress();
            }
            Checks.isTrue(received <= limit,
                    () -> new BoundedHttp.ResponseLimitException("HTTP 响应超过 " + limit + " 字节上限"));
        }
        return count;
    }
}
