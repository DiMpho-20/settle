package dev.settle.simulator;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** A simulated participant bank. Simulation only: accounts and money are synthetic. */
@SpringBootApplication
@ConfigurationPropertiesScan
public class ParticipantSimulatorApplication {

    public static void main(String[] args) {
        SpringApplication.run(ParticipantSimulatorApplication.class, args);
    }
}
