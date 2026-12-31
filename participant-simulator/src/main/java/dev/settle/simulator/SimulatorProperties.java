package dev.settle.simulator;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param bankCode this simulated bank's code (creditor agent it answers for)
 * @param settleUrl base URL of Settle, where status reports are sent
 * @param reportDelay how long after receiving an instruction the status report is sent
 * @param accounts beneficiary account numbers that exist at this bank
 * @param journal file the bank recovers its books from after a restart; unset keeps them in memory only
 * @param profile what the bank is usually like
 * @param settleBankCode the code Settle has as a bank
 * @param paymentLifetime how long after a customer's payment Settle may still credit it
 * @param clockSkewMargin how much later than the expiry this bank asks what became of a payment, in case
 *     its clock is ahead of Settle's
 * @param requestTimeout how long this bank waits for Settle's answer to a payment
 */
@ConfigurationProperties("sim")
public record SimulatorProperties(String bankCode, String settleUrl, Duration reportDelay, List<String> accounts,
                                  Path journal, BankProfile profile, String settleBankCode, Duration paymentLifetime,
                                  Duration clockSkewMargin, Duration requestTimeout) {

    public SimulatorProperties {
        bankCode = bankCode == null ? "SIMA" : bankCode;
        settleUrl = settleUrl == null ? "http://localhost:8080" : settleUrl;
        reportDelay = reportDelay == null ? Duration.ofMillis(100) : reportDelay;
        accounts = accounts == null ? List.of("B-100", "B-200", "B-300") : List.copyOf(accounts);
        profile = profile == null ? BankProfile.RELIABLE : profile;
        settleBankCode = settleBankCode == null ? "SETTLE" : settleBankCode;
        paymentLifetime = paymentLifetime == null ? Duration.ofSeconds(60) : paymentLifetime;
        clockSkewMargin = clockSkewMargin == null ? Duration.ofSeconds(5) : clockSkewMargin;
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(3) : requestTimeout;
        journal = journal == null || journal.toString().isBlank() ? null : journal;
    }
}
