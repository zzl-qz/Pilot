package com.pilot.server.search;

/** 测试用长驻进程：命令行携带旧版 SearXNG 标记，用于验证遗留进程清理。 */
public final class LegacySearchDormantProcess {
    private LegacySearchDormantProcess() {
    }

    public static void main(String[] args) throws InterruptedException {
        Thread.sleep(60_000);
    }
}
