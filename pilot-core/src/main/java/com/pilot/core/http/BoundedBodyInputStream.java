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

    /**
     * 包装底层响应流，绑定所属 HTTP 会话和允许读取的字节上限
     */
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

    /**
     * 受限读取响应字节：每次读前后检查线程中断与会话超时，超过 limit+1 立刻抛超限异常防止撑爆内存
     */
    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) {
            return 0;
        }

        // 读前先查线程中断和已有超时/关闭错误，及时把阻塞中的底层连接一起掐掉
        if (Thread.currentThread().isInterrupted()) {
            exchange.abortForCancel();
        }
        exchange.checkFailure();

        // 故意多允许读 1 字节（limit - received + 1），这样刚好超上限时能立刻察觉并抛 ResponseLimitException
        int count;
        try {
            count = in.read(bytes, offset, (int) Math.min(length, limit - received + 1));
        } catch (IOException e) {
            exchange.checkFailure();
            throw e;
        }

        // 读完再核对一次超时失败（优先报真实超时而非流被关导致的普通 IOException），再累加字节并刷新进度
        exchange.checkFailure();
        if (count <= 0) return count;
        received += count;
        if (exchange.tracksByteProgress()) exchange.progress();
        Checks.isTrue(received <= limit,
                () -> new BoundedHttp.ResponseLimitException("HTTP 响应超过 " + limit + " 字节上限"));
        return count;
    }
}
