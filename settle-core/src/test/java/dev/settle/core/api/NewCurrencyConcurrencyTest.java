package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.ClearedPayments;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.StubParticipant;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/** The internal accounts of a currency are created by whichever payment needs them first. */
@IntegrationTest
@Import(ClearedPayments.class)
class NewCurrencyConcurrencyTest {

    static final int PAYMENTS = 12;

    @LocalServerPort int port;
    @Autowired LedgerFixtures fixtures;
    @Autowired ClearedPayments currencies;
    @Autowired JdbcClient jdbc;
    @Autowired ParticipantRegistry participants;

    final StubParticipant bank = StubParticipant.start();

    @AfterEach
    void tearDown() {
        bank.close();
    }

    @RepeatedTest(3)
    void simultaneousFirstPaymentsInACurrencyAllSucceed() throws Exception {
        RestClient http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        participants.upsert(bank.code(), "Stub bank", bank.baseUrl());
        Currency currency = currencies.unusedCurrency();
        List<Long> payers = new ArrayList<>();
        for (int i = 0; i < PAYMENTS; i++) {
            payers.add(fixtures.customer(currency, 100).id().value());
        }

        CountDownLatch start = new CountDownLatch(1);
        List<Integer> statuses = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(PAYMENTS)) {
            List<Future<Integer>> answers = payers.stream().map(payer -> executor.submit(() -> {
                start.await();
                return ApiFixtures.pay(http, UUID.randomUUID().toString(), Map.of("payerAccountId", payer,
                        "beneficiary", Map.of("bankCode", bank.code(), "accountNumber", "B-100"),
                        "amount", "1.00", "currency", currency.getCurrencyCode())).getStatusCode().value();
            })).toList();
            start.countDown();
            for (Future<Integer> answer : answers) {
                statuses.add(answer.get());
            }
        }

        assertThat(statuses).hasSize(PAYMENTS).containsOnly(202);
        assertThat(jdbc.sql("""
                        SELECT -b.balance FROM account a JOIN account_balance b ON b.account_id = a.id WHERE a.code = ?
                        """).param("IN-TRANSIT-" + currency.getCurrencyCode()).query(Long.class).list())
                .containsExactly(PAYMENTS * 100L);
        payers.forEach(payer -> ApiFixtures.rejectAll(http, jdbc, bank.code(), payer, 1));
    }
}
