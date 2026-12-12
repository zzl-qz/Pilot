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

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class PilotServerApplication {
    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("maintenance")) {
            int status = MaintenanceCli.run(Arrays.copyOfRange(args, 1, args.length), System.out, System.err);
            if (status != 0) {
                System.exit(status);
            }
            return;
        }
        if (AcpCli.matches(args)) {
            PrintStream protocolOut = System.out;
            System.setOut(System.err);
            int status;
            try {
                status = AcpCli.run(args, System.in, protocolOut, System.err);
            } finally {
                System.setOut(protocolOut);
            }
            if (status != 0) {
                System.exit(status);
            }
            return;
        }
        if (HeadlessCli.matches(args)) {
            int status = HeadlessCli.run(args, System.in, System.out, System.err);
            if (status != 0) {
                System.exit(status);
            }
            return;
        }
        FrontendStartup.prepare();
        SpringApplication application = new SpringApplication(PilotServerApplication.class);
        application.addInitializers(MaintenanceCli::lockServer);
        application.run(args);
    }
}
