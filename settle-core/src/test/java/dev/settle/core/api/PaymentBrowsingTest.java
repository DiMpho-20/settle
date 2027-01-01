package dev.settle.core.api;

import static dev.settle.core.api.ApiFixtures.openAccount;
import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/** Lists of payments and account statements, as the API gives them. */
@IntegrationTest
class PaymentBrowsingTest {

    @LocalServerPort int port;
    @Autowired ParticipantRegistry participants;
    @Autowired MeterRegistry meters;

    RestClient http;
    String unique;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> {}).build();
        unique = UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    void pagesFollowEachOtherWithoutGapsOrRepeats() {
        long payer = openAccount(http, "100.00");
        long payee = openAccount(http, null);
        List<Object> made = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            made.add(pay(payer, payee, "1.00", unique + " " + i));
        }
        List<Object> newestFirst = new ArrayList<>(made);
        Collections.reverse(newestFirst);

        Map<?, ?> first = list("payerAccountId={a}&limit=3", payer);
        assertThat(ids(first)).isEqualTo(newestFirst.subList(0, 3));
        // One that arrives while somebody is reading moves nothing on the following pages.
        String late = pay(payer, payee, "1.00", unique + " late");
        Map<?, ?> second = list("payerAccountId={a}&limit=3&cursor={c}", payer, first.get("next"));
        Map<?, ?> third = list("payerAccountId={a}&limit=3&cursor={c}", payer, second.get("next"));
        assertThat(ids(second)).isEqualTo(newestFirst.subList(3, 6));
        assertThat(ids(third)).isEqualTo(newestFirst.subList(6, 7));
        assertThat(third.get("next")).isNull();
        assertThat(ids(list("payerAccountId={a}", payer)).getFirst()).isEqualTo(late);

        made.add(late);
        Map<?, ?> oldest = list("payerAccountId={a}&order=oldest&limit=8", payer);
        assertThat(ids(oldest)).as("exactly one full page").isEqualTo(made);
        assertThat(oldest.get("next")).isNull();
    }

    @Test
    void paymentsAreFoundByWhatIsKnownAboutThem() {
        String bank = "BRW" + unique.toUpperCase();
        participants.upsert(bank, "Bank", "http://localhost:1");
        long payer = openAccount(http, "20.00");
        long payee = openAccount(http, null);
        Instant before = Instant.now().minusSeconds(1);
        String completed = pay(payer, payee, "5.00", "Rent " + unique);
        String rejected = pay(payer, payee, "500.00", "rent " + unique + " 100%_off");
        String elsewhere = submit(Map.of("payerAccountId", payer, "beneficiary", Map.of("bankCode", bank, "accountNumber", "B-1"),
                "amount", "2.00", "currency", "ZAR", "reference", "invoice " + unique));

        assertThat(ids(list("payerAccountId={a}&state=REJECTED", payer))).containsExactly(rejected);
        assertThat(ids(list("payerAccountId={a}&state=REJECTED&state=COMPLETED", payer))).containsExactly(rejected, completed);
        assertThat(ids(list("payeeAccountId={a}", payee))).containsExactly(rejected, completed);
        assertThat(ids(list("accountId={a}", payee))).containsExactly(rejected, completed);
        assertThat(ids(list("accountId={a}", payer))).containsExactly(elsewhere, rejected, completed);
        assertThat(ids(list("bank={b}", bank))).containsExactly(elsewhere);
        assertThat(ids(list("reference={r}", "RENT " + unique))).containsExactly(rejected, completed);
        assertThat(ids(list("reference={r}", "rent " + unique + " 100%_"))).containsExactly(rejected);
        assertThat(ids(list("reference={r}", "%" + unique))).as("a typed % is a %").isEmpty();
        assertThat(ids(list("payerAccountId={a}&from={f}", payer, before))).hasSize(3);
        assertThat(ids(list("payerAccountId={a}&to={t}", payer, before))).isEmpty();

        assertThat(items(list("bank={b}", bank)).getFirst()).containsEntry("payeeBank", bank).containsEntry("payee", bank + " B-1")
                .containsEntry("amount", "2.00").containsEntry("reference", "invoice " + unique).containsEntry("payeeAccountId", null);
        assertThat(items(list("payerAccountId={a}&state=REJECTED", payer)).getFirst()).containsEntry("rejectionReason", "INSUFFICIENT_FUNDS");
    }

    @ParameterizedTest
    @ValueSource(strings = {"limit=0", "limit=101", "limit=-1", "limit=many", "cursor=!!", "cursor=AAAA", "state=GONE", "order=sideways", "from=yesterday",
            "from=2027-01-02T00:00:00Z&to=2027-01-01T00:00:00Z", "from=-100000-01-01T00:00:00Z", "payerAccountId=x"})
    void whatCannotBeReadIsRefused(String query) {
        ResponseEntity<String> answer = http.get().uri("/payments?" + query).retrieve().toEntity(String.class);
        assertThat(answer.getStatusCode().value()).as(answer.getBody()).isEqualTo(400);
        assertThat(answer.getBody()).contains("https://settle.dev/problems/invalid-request");
    }

    @Test
    void aStatementShowsEveryMovementWithTheBalanceAfterIt() {
        String bank = "STM" + unique.toUpperCase();
        participants.upsert(bank, "Bank", "http://localhost:1");
        long payer = openAccount(http, "100.00");
        long friend = openAccount(http, "50.00");
        String sent = pay(payer, friend, "30.00", "rent");
        String received = pay(friend, payer, "5.50", null);
        String elsewhere = submit(Map.of("payerAccountId", payer, "beneficiary", Map.of("bankCode", bank, "accountNumber", "B-1"),
                "amount", "20.00", "currency", "ZAR", "reference", "invoice"));
        pay(payer, friend, "5000.00", "too much"); // moves nothing, so it is not on the statement

        Map<?, ?> statement = get("/accounts/{a}/statement", payer);

        assertThat(items(statement, "lines")).extracting(line -> line.get("description") + "|" + line.get("direction") + "|" + line.get("amount")
                + "|" + line.get("balanceAfter") + "|" + line.get("reference") + "|" + line.get("paymentId")).containsExactly(
                "Payment to|DEBIT|20.00|55.50|invoice|" + elsewhere,
                "Payment from|CREDIT|5.50|75.50|null|" + received,
                "Payment to|DEBIT|30.00|70.00|rent|" + sent,
                "Synthetic deposit|CREDIT|100.00|100.00|null|null");
        assertThat(items(statement, "lines").getFirst()).containsEntry("counterparty", bank + " B-1");
        assertThat(((Map<?, ?>) statement.get("account")).get("balance")).isEqualTo("55.50");

        // The balances are right on every page, not only on the first.
        List<Object> balances = new ArrayList<>();
        Object cursor = null;
        do {
            Map<?, ?> page = cursor == null ? get("/accounts/{a}/statement?limit=1", payer) : get("/accounts/{a}/statement?limit=1&cursor={c}", payer, cursor);
            items(page, "lines").forEach(line -> balances.add(line.get("balanceAfter")));
            cursor = page.get("next");
        } while (cursor != null);
        assertThat(balances).containsExactly("55.50", "75.50", "70.00", "100.00");
        assertThat(items(get("/accounts/{a}/statement?to={t}", payer, Instant.now().minusSeconds(3600)), "lines")).isEmpty();
    }

    @Test
    void onlyCustomersHaveStatements() {
        openAccount(http, "1.00"); // the account that funds deposits exists now
        long accounts = ((Number) items(get("/accounts?limit=1")).getFirst().get("id")).longValue();
        assertThat(http.get().uri("/accounts/{a}/statement", accounts + 1_000_000).retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(404);
        assertThat(items(get("/accounts?limit=100"))).allSatisfy(account -> assertThat((String) account.get("code")).startsWith("CUST-"));
    }

    @Test
    void accountsAreFoundByNameOrCode() {
        Map<?, ?> created = http.post().uri("/sim/accounts").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "Nandi " + unique, "currency", "ZAR")).retrieve().body(Map.class);
        assertThat(items(get("/accounts?search={s}", "nandi " + unique))).singleElement().satisfies(found ->
                assertThat(found).containsEntry("id", created.get("id")).containsEntry("balance", "0.00").containsEntry("code", created.get("code")));
        assertThat(items(get("/accounts?search={s}", ((String) created.get("code")).toLowerCase()))).hasSize(1);
        assertThat(items(get("/accounts?search={s}", "nobody " + unique))).isEmpty();
    }

    /** One query for a list and four for a statement, however many rows there are. */
    @Test
    void longListsNeedNoMoreQueries() {
        long payer = openAccount(http, "100.00");
        long payee = openAccount(http, null);
        pay(payer, payee, "1.00", null);
        long list = queriesOf("/payments?payerAccountId=" + payer);
        long statement = queriesOf("/accounts/" + payer + "/statement");
        for (int i = 0; i < 10; i++) {
            pay(payer, payee, "1.00", null);
        }
        assertThat(queriesOf("/payments?payerAccountId=" + payer)).isEqualTo(list).isEqualTo(1);
        assertThat(queriesOf("/accounts/" + payer + "/statement")).isEqualTo(statement).isLessThanOrEqualTo(4);
    }

    private long queriesOf(String path) {
        long before = meters.get("hikaricp.connections.usage").timer().count();
        http.get().uri(path).retrieve().toBodilessEntity();
        return meters.get("hikaricp.connections.usage").timer().count() - before;
    }

    private String pay(long payer, long payee, String amount, String reference) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("payerAccountId", payer, "payeeAccountId", payee, "amount", amount, "currency", "ZAR"));
        body.put("reference", reference);
        return submit(body);
    }

    private String submit(Map<String, Object> body) {
        return (String) http.post().uri("/payments").header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(Map.class).get("id");
    }

    private Map<?, ?> list(String query, Object... values) {
        return get("/payments?" + query, values);
    }

    private Map<?, ?> get(String path, Object... values) {
        return http.get().uri(path, values).retrieve().body(Map.class);
    }

    private static List<Map<String, Object>> items(Map<?, ?> page) {
        return items(page, "items");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<?, ?> page, String field) {
        assertThat(page.get(field)).as(page.toString()).isNotNull();
        return (List<Map<String, Object>>) page.get(field);
    }

    private static List<Object> ids(Map<?, ?> page) {
        return items(page).stream().map(item -> item.get("id")).toList();
    }
}
