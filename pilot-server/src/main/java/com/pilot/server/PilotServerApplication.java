package com.pilot.server;

import java.io.PrintStream;
import java.util.Arrays;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.pilot.server.acp.AcpCli;
import com.pilot.server.cli.HeadlessCli;
import com.pilot.server.frontend.FrontendStartup;
import com.pilot.server.maintenance.backup.MaintenanceCli;

/**
 * Pilot 服务端统一启动入口：按命令行参数优先分发维护工具、ACP 协议桥接与无头 CLI 模式，
 * 未命中子命令时初始化前端资源与数据目录锁并启动 Spring Boot 服务。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class PilotServerApplication {

    private static final String MAINTENANCE_COMMAND = "maintenance"; // 离线维护备份子命令入口

    public static void main(String[] args) {
        String[] safeArgs = args == null ? new String[0] : args;
        if (dispatchCliMode(safeArgs)) {
            return;
        }
        FrontendStartup.prepare();
        SpringApplication application = new SpringApplication(PilotServerApplication.class);
        application.addInitializers(MaintenanceCli::lockServer);
        application.run(safeArgs);
    }

    private static boolean dispatchCliMode(String[] args) {
        if (args.length > 0 && MAINTENANCE_COMMAND.equals(args[0])) {
            int status = MaintenanceCli.run(Arrays.copyOfRange(args, 1, args.length), System.out, System.err);
            exitIfFailed(status);
            return true;
        }
        if (AcpCli.matches(args)) {
            // ACP 模式将标准输出独占为 JSON-RPC 协议流，日志统一切至标准错误流
            PrintStream protocolOut = System.out;
            System.setOut(System.err);
            int status;
            try {
                status = AcpCli.run(args, System.in, protocolOut, System.err);
            } finally {
                System.setOut(protocolOut);
            }
            exitIfFailed(status);
            return true;
        }
        if (HeadlessCli.matches(args)) {
            int status = HeadlessCli.run(args, System.in, System.out, System.err);
            exitIfFailed(status);
            return true;
        }
        return false;
    }

    private static void exitIfFailed(int status) {
        if (status != 0) {
            System.exit(status);
        }
    }
}
