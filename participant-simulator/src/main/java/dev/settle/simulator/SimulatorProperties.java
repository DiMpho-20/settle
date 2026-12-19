package dev.settle.simulator;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param bankCode this simulated bank's code (creditor agent it answers for)
 * @param settleUrl base URL of Settle, where status reports are sent
 * @param reportDelay how long after receiving an instruction the status report is sent
 * @param accounts beneficiary account numbers that exist at this bank
 */
@ConfigurationProperties("sim")
public record SimulatorProperties(String bankCode, String settleUrl, Duration reportDelay, List<String> accounts) {

    public SimulatorProperties {
        bankCode = bankCode == null ? "SIMA" : bankCode;
        settleUrl = settleUrl == null ? "http://localhost:8080" : settleUrl;
        reportDelay = reportDelay == null ? Duration.ofMillis(100) : reportDelay;
        accounts = accounts == null ? List.of("B-100", "B-200", "B-300") : List.copyOf(accounts);
    }
}
