package dev.settle.core;

import dev.settle.core.invariants.InvariantCheckCommand;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class SettleApplication {

    public static void main(String[] args) {
        if (InvariantCheckCommand.requestedBy(args)) {
            System.exit(InvariantCheckCommand.run(args, System.out));
        }
        SpringApplication.run(SettleApplication.class, args);
    }
}
