package com.relayops;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class RelayOpsBackendApplication {
    public static void main(String[] args) {
        if (MigrateOnly.requested(args, System.getenv())) {
            MigrateOnly.runAndExit(System.getenv());
            return;
        }
        SpringApplication.run(RelayOpsBackendApplication.class, args);
    }
}
