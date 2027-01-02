package dev.settle.core.browser;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.assertions.PlaywrightAssertions;
import com.microsoft.playwright.options.AriaRole;
import dev.settle.core.SettleApplication;
import dev.settle.core.api.EndToEndClient;
import dev.settle.core.db.TransactionRunner;
import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.Beneficiary;
import dev.settle.core.payments.PaymentService;
import dev.settle.core.payments.SubmitPayment;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.Await;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.SimulatedBankProcess;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/**
 * The console as a person uses it: a real browser, Settle with its background loops, and a simulated
 * bank. One Settle has no login, as for a local demonstration, and one has it, as when deployed.
 *
 * <p>Runs with {@code -Pbrowser}. {@code SETTLE_BROWSER} names the Chrome or Chromium to use.
 */
@Tag("browser")
class ConsoleBrowserTest {

    static final Path SCREENSHOTS = Path.of("target/browser");

    @TempDir static Path directory;
    static IsolatedDatabase database;
    static IsolatedDatabase databaseWithLogin;
    static ConfigurableApplicationContext settle;
    static ConfigurableApplicationContext settleWithLogin;
    static SimulatedBankProcess bank;
    static SimulatedBankProcess otherBank;
    static SimulatedBankProcess bankInMemory;
    static SimulatedBankProcess bankWithToken;
    static EndToEndClient client;
    static RestClient http;
    static String url;
    static String urlWithLogin;
    static Playwright playwright;
    static Browser chrome;

    BrowserContext context;
    Page page;
    final List<String> scriptErrors = new ArrayList<>();
    String test;

    @BeforeAll
    static void start() {
        database = IsolatedDatabase.create(2);
        settle = run(database,
                "--settle.settlement.cycle-length=2s",
                "--settle.settlement.poll-interval=100ms",
                "--settle.reconciliation.poll-interval=100ms",
                "--settle.outbox.poll-interval=50ms",
                "--settle.switch.request-timeout=400ms",
                "--settle.resolution.sweep-interval=50ms",
                "--settle.resolution.instruction-lifetime=6s",
                "--settle.resolution.clock-skew-margin=400ms",
                "--settle.resolution.report-deadline=700ms",
                "--settle.resolution.first-enquiry-delay=100ms",
                "--settle.resolution.max-enquiry-delay=300ms",
                "--settle.switch.participants[0].code=SIMA",
                "--settle.switch.participants[0].base-url=http://localhost:1");
        url = address(settle);
        bank = new SimulatedBankProcess("SIMA", List.of("B-200"), directory.resolve("bank.jsonl"), url).start();
        settle.getBean(ParticipantRegistry.class).upsert("SIMA", "Simulated bank", bank.url());
        otherBank = new SimulatedBankProcess("SIMB", List.of("B-200"), directory.resolve("other-bank.jsonl"), url).start();
        settle.getBean(ParticipantRegistry.class).upsert("SIMB", "Another bank", otherBank.url());
        bankInMemory = new SimulatedBankProcess("SIMM", List.of("B-200"), null, url).start();
        settle.getBean(ParticipantRegistry.class).upsert("SIMM", "Bank without a journal", bankInMemory.url());
        settle.getBean(ParticipantRegistry.class).upsert("SILENT", "Unreachable bank", "http://localhost:1");
        http = RestClient.create(url);
        client = new EndToEndClient(http);

        databaseWithLogin = IsolatedDatabase.create(2);
        settleWithLogin = run(databaseWithLogin,
                "--settle.security.enabled=true",
                "--settle.security.operator-username=thandi",
                "--settle.security.operator-password=correct horse battery",
                "--settle.security.participant-token=bank-secret",
                "--settle.security.guest.enabled=true",
                "--settle.outbox.poll-interval=50ms",
                "--settle.switch.request-timeout=400ms");
        settleWithLogin.getBean(ParticipantRegistry.class).upsert("SILENT", "Unreachable bank", "http://localhost:1");
        urlWithLogin = address(settleWithLogin);
        bankWithToken = new SimulatedBankProcess("SIMT", List.of("B-200"), directory.resolve("bank-with-token.jsonl"), urlWithLogin)
                .with("sim.settle-token", "bank-secret").start();
        settleWithLogin.getBean(ParticipantRegistry.class).upsert("SIMT", "Bank with a token", bankWithToken.url());

        playwright = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
        String installed = System.getenv("SETTLE_BROWSER");
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions();
        chrome = playwright.chromium().launch(installed == null ? options.setChannel("chrome") : options.setExecutablePath(Path.of(installed)));
        PlaywrightAssertions.setDefaultAssertionTimeout(15_000);
    }

    private static ConfigurableApplicationContext run(IsolatedDatabase database, String... settings) {
        return new SpringApplicationBuilder(SettleApplication.class).run(Stream.concat(
                Stream.of("--server.port=0", "--spring.datasource.url=" + PostgresTestcontainer.jdbcUrl(database.name())),
                Stream.of(settings)).toArray(String[]::new));
    }

    private static String address(ConfigurableApplicationContext settle) {
        return "http://localhost:" + settle.getEnvironment().getProperty("local.server.port");
    }

    @AfterAll
    static void stop() {
        Stream.<AutoCloseable>of(playwright, settle, settleWithLogin, bank, otherBank, bankInMemory, bankWithToken, database, databaseWithLogin).forEach(open -> {
            try {
                open.close();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @BeforeEach
    void openBrowser(TestInfo info) {
        test = info.getTestMethod().orElseThrow().getName();
        open(new Browser.NewContextOptions().setViewportSize(1440, 1000));
    }

    private void open(Browser.NewContextOptions options) {
        context = chrome.newContext(options);
        page = context.newPage();
        page.onPageError(scriptErrors::add);
    }

    @AfterEach
    void nothingBroke() {
        page.screenshot(new Page.ScreenshotOptions().setPath(SCREENSHOTS.resolve(test + ".png")).setFullPage(true));
        context.close();
        bank.behave(Map.of());
        // An address that cannot be read would keep the list of banks from the tests that follow.
        database.jdbc().sql("UPDATE participant SET base_url = 'http://localhost:1' WHERE code = 'BROKEN'").update();
        assertThat(scriptErrors).isEmpty();
        assertThat(new InvariantChecker(database.jdbc()).check()).isEmpty();
    }

    @Test
    void theLabLosesAnAnswerAndShowsThatTheMoneyWasPaidOnce() {
        page.navigate(url + "/console/lab.html");
        button("Lose the answer").click();

        assertThat(page.locator("#verdict")).hasText("Paid once");
        assertThat(page.locator("#books")).containsText("SIMA paid B-200once");
        assertThat(page.locator("#books")).containsText("Thandi has nowR0.00");
        assertThat(page.locator("#checks")).not().containsText("broken");
        assertThat(page.locator("#chart")).containsText("Unknown. No refund yet.");
        assertThat(button("Lose the answer")).isEnabled();
    }

    @Test
    void theLabBreaksTheBankThatWasChosenAndNoOther() {
        long atTheFirst = bank.balance("B-200");
        page.navigate(url + "/console/lab.html");
        page.locator("#bank").selectOption("SIMB");
        assertThat(button("Lose the answer")).containsText("SIMB pays, but Settle never hears");
        button("Lose the answer").click();

        assertThat(page.locator("#verdict")).hasText("Paid once");
        assertThat(page.locator("#books")).containsText("SIMB paid B-200once");
        assertThat(page.locator(".sides")).containsText("SIMB");
        assertThat(bank.balance("B-200")).isEqualTo(atTheFirst);
    }

    @Test
    void theLabWaitsUntilALostOrLateInstructionCanNoLongerArrive() {
        page.navigate(url + "/console/lab.html");
        for (String failure : List.of("Lose the instruction", "Deliver it late")) {
            button(failure).click();
            assertThat(page.locator("#why")).containsText("Settle waits until the instruction can no longer arrive.");
            assertThat(page.locator("#verdict")).hasText("Refunded once", new LocatorAssertions.HasTextOptions().setTimeout(30_000));
            assertThat(page.locator("#books")).containsText("SIMA paid B-200never");
            assertThat(page.locator("#books")).containsText("Thandi has nowR250.00");
            assertThat(page.locator("#checks")).not().containsText("broken");
        }
    }

    @Test
    void theLabExplainsAFailureThatThisBankCannotShow() {
        page.navigate(url + "/console/lab.html");
        assertThat(button("Crash the bank")).isEnabled();
        page.locator("#bank").selectOption("SIMM");
        assertThat(button("Crash the bank")).isDisabled();
        assertThat(button("Crash the bank")).containsText("SIMM keeps its books in memory here.");
        assertThat(button("Lose the answer")).isEnabled();

        page.locator("#bank").selectOption("SILENT");
        assertThat(page.locator("#notice")).containsText("SILENT does not answer. It may be starting");
    }

    /** The bank stays away for longer than the page waits. Settle does not guess, and the page says so. */
    @Test
    void aRunWithoutAnOutcomeSaysWhatSettleDoesNow() {
        page.route("**/sim/lab/runs", route -> route.fulfill(new Route.FulfillOptions().setStatus(202).setContentType("application/json")
                .setBody("{\"paymentId\":\"" + client.payOffUs(client.openAccount("250.00"), "SILENT", "X-1", "Bob", "40.00").get("id")
                        + "\",\"scenario\":\"LOSE_ANSWER\",\"expectedSeconds\":1,\"givesUpAfterSeconds\":1}")));
        page.navigate(url + "/console/lab.html");
        button("Lose the answer").click();

        assertThat(page.locator("#verdict")).hasText("Not decided yet");
        assertThat(page.locator("#why")).containsText("so Settle keeps the money in transit and goes on asking");
        page.locator("#to-desk").click();
        assertThat(page.locator("#state")).hasText("Unknown");
    }

    /** Both sides are compared in the page: the customer's balance here, and what the bank took from its customer. */
    @Test
    void aBankPaysACustomerOnceWhateverHappensToTheMessages() {
        page.navigate(url + "/console/incoming.html");
        assertThat(page.locator("#bank")).hasValue("SIMA");
        for (String attempt : List.of("Send it once", "Lose the answers", "Send five copies", "Use a new message")) {
            button(attempt).click();
            assertThat(page.locator("#outcome-title")).hasText("Credited once");
            assertThat(page.locator("#outcome-text")).containsText("Sipho has R250.00, and SIMA took one payment");
            page.evaluate("document.getElementById('outcome-title').textContent = ''"); // so that the next one has to say it again
        }
        assertThat(page.locator("#steps")).containsText("was already credited in message");
        for (String attempt : List.of("Name no such account", "Arrive too late")) {
            button(attempt).click();
            assertThat(page.locator("#outcome-title")).hasText("Nobody was credited");
            assertThat(page.locator("#outcome-text")).containsText("SIMA took nothing from its customer");
            page.evaluate("document.getElementById('outcome-title').textContent = ''");
        }
        assertThat(page.locator("#steps")).containsText("Turned away");
    }

    /** From the payment to the cycle in which the bank pays for it. */
    @Test
    void anIncomingPaymentIsFollowedToItsSettlement() {
        page.navigate(url + "/console/incoming.html");
        page.locator("#bank").selectOption("SIMB");
        button("Send it once").click();
        assertThat(page.locator("#outcome-title")).hasText("Credited once");
        assertThat(page.locator("#state")).hasText("Settled");
        assertThat(page.locator("#steps")).containsText("Settled with the bank");
        assertThat(page.locator("#entries")).containsText("Owed by SIMB");

        page.locator("#to-cycle").click();

        assertThat(page.locator("#positions")).containsText("SIMB");
        assertThat(page.locator("#positions")).containsText("R250.00");
        assertThat(page.locator("#banks")).containsText("SIMB booked");
        assertThat(page.locator("#entry")).containsText("Owed by SIMB");
    }

    @Test
    void anOperatorReviewsABankThatContradictedItself() {
        page.navigate(url + "/console/lab.html");
        button("Contradict itself").click();
        assertThat(page.locator("#verdict")).hasText("Paid once");
        page.locator("#to-desk").click();

        assertThat(page.locator("#state")).hasText("Conflict");
        assertThat(page.locator("#attention")).containsText("SIMA said it was paid, then said it was rejected.");
        assertThat(page.locator("#submit")).isDisabled();
        page.locator("#operator").fill("Naledi");
        page.locator("#reason").fill("The bank withdrew its second report");
        page.waitForTimeout(2_500); // the page refreshes every 2 seconds
        assertThat(page.locator("#reason")).hasValue("The bank withdrew its second report");
        button("Mark as reviewed").click();

        assertThat(page.locator("#steps")).containsText("Reviewed by Naledi");
        assertThat(page.locator("#action")).isHidden();
        assertThat(page.locator("#attention")).not().containsText("then said it was rejected");
    }

    @Test
    void anOperatorRefundsAPaymentOnlyOnceItCanNoLongerArrive() {
        long payer = client.openAccount("250.00");
        String payment = (String) client.payOffUs(payer, "SILENT", "X-1", "Bob", "40.00").get("id");
        page.navigate(url + "/console/desk.html#payment-" + payment);

        assertThat(page.locator("#state")).hasText("Unknown");
        assertThat(page.locator("#info-title")).containsText("You can decide from");
        assertThat(page.locator("#action")).isHidden();

        assertThat(page.locator("#action-title")).hasText("What did the bank tell you?");
        page.locator("#operator").fill("Naledi");
        page.locator("#reason").fill("The bank confirmed it never paid");
        assertThat(page.locator("#submit")).isDisabled();
        page.locator("#choice button[value=REVERSED]").click();
        button("Refund R40.00").click();

        assertThat(page.locator("#state")).hasText("Reversed");
        assertThat(page.locator("#steps")).containsText("Refunded by Naledi");
        assertThat(page.locator("#entries")).containsText("Still in transit");
        assertThat(client.balance(payer)).isEqualTo("250.00");
    }

    @Test
    void aDifferenceWithTheBankIsExplainedByAPerson() {
        // The bank gets the first line of its statement wrong, which must not be a payment of another test.
        Await.until(Duration.ofSeconds(20), () -> database.jdbc()
                .sql("SELECT count(*) FROM payment WHERE state = 'CLEARED'").query(Long.class).single() == 0);
        bank.behave(Map.of("statementFault", "WRONG_AMOUNT"));
        String payment = (String) client.payOffUs(client.openAccount("250.00"), "SIMA", "B-200", "Bob", "30.00").get("id");
        Await.until(Duration.ofSeconds(20), () -> http.get().uri("/ops/reconciliation-exceptions").retrieve().body(List.class).stream()
                .anyMatch(e -> payment.equals(((Map<?, ?>) e).get("paymentId"))));
        page.navigate(url + "/console/desk.html#payment-" + payment);
        page.locator("#to-cycle").click();

        assertThat(page.locator("#state")).hasText("Difference");
        assertThat(page.locator("#differences")).containsText("SIMA booked a different amount");
        page.locator("#operator").fill("Naledi");
        page.locator("#reason").fill("The bank corrected its books");
        page.locator("#submit").click();

        assertThat(page.locator("#differences")).containsText("Closed by Naledi: The bank corrected its books");
        assertThat(page.locator("#state")).hasText("Explained");
        assertThat(page.locator("#action")).isHidden();
    }

    @Test
    void anOperatorMakesTheCentralBankRefuseAndSeesTheCycleSettleLater() {
        page.navigate(url + "/console/settlement.html");
        assertThat(page.locator("#scenario-now")).hasText("The central bank works as usual.");
        page.locator("#scenario").selectOption("REFUSE");
        page.locator("#use-scenario").click();
        assertThat(page.locator("#scenario-now")).hasText("The next request will be refused.");

        client.payOffUs(client.openAccount("50.00"), "SIMA", "B-200", "Refused payee", "12.34");
        com.microsoft.playwright.Locator cycle = page.locator("#cycles .item").filter(new com.microsoft.playwright.Locator.FilterOptions().setHasText("The central bank refused to settle it"));
        cycle.click();
        String address = page.url();

        assertThat(page.locator("#state")).hasText("Refused");
        assertThat(page.locator("#confirmation")).containsText("It refused: SETTLE does not have enough money at the central bank. Settle asked once without a confirmation");
        assertThat(page.locator("#no-entry")).hasText("It is posted when the central bank confirms.");

        assertThat(page.locator("#confirmation")).containsText("Before that, Settle asked once without a confirmation. The money moved once.");
        assertThat(page.locator("#entry")).containsText("12.34");
        assertThat(page).hasURL(address);
    }

    /** A bank books a payment just before the cut-off, and Settle hears of it just after. */
    @Test
    void aPaymentThatWasOnTheStatementBeforeIsNotCalledNothing() {
        String cycle = """
                {"id":7,"currency":"ZAR","businessDate":"2027-01-01","opensAt":"2027-01-01T10:00:00Z","closesAt":"2027-01-01T10:00:20Z",
                 "status":"SETTLED","settledAt":"2027-01-01T10:00:21Z","journalEntryId":null,"positions":[
                 {"bankCode":"SIMA","own":false,"payments":1,"outgoing":"250.00","incomingPayments":0,"incoming":"0.00","net":"250.00"},
                 {"bankCode":"SIMB","own":false,"payments":0,"outgoing":"0.00","incomingPayments":1,"incoming":"30.00","net":"-30.00"}],
                 "statements":[{"bankCode":"SIMA","receivedAt":"2027-01-01T10:00:30Z","lines":0,"total":"0.00","matched":0,"exceptions":0,"openExceptions":0},
                 {"bankCode":"SIMB","receivedAt":"2027-01-01T10:00:30Z","lines":1,"total":"30.00","matched":1,"exceptions":0,"openExceptions":0}]}""";
        page.route("**/ops/settlement-cycles", route -> route.fulfill(
                new com.microsoft.playwright.Route.FulfillOptions().setContentType("application/json").setBody("[" + cycle + "]")));
        page.route("**/ops/settlement-cycles/7", route -> route.fulfill(
                new com.microsoft.playwright.Route.FulfillOptions().setContentType("application/json").setBody(cycle)));

        page.navigate(url + "/console/settlement.html#cycle-7");

        assertThat(page.locator("#banks")).containsText("SIMA booked R0.00 in 0 lines: nothing new, its statement before had everything.");
        assertThat(page.locator("#parties")).containsText("paid in the end, with 2 banks, for 2 payments");
    }

    @Test
    void namesFromTheApiAreShownAsTextAndNeverRun() {
        String hostile = "<img src=x onerror=\"document.title='owned'\">";
        Map<?, ?> payer = http.post().uri("/sim/accounts").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", hostile, "currency", "ZAR")).retrieve().body(Map.class);
        long account = ((Number) payer.get("id")).longValue();
        http.post().uri("/sim/accounts/{id}/deposits", account).header("Idempotency-Key", java.util.UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", "5.00")).retrieve().toBodilessEntity();
        String payment = (String) client.payOffUs(account, "SIMA", "B-200", hostile, "5.00").get("id");
        page.navigate(url + "/console/desk.html#payment-" + payment);

        assertThat(page.locator("#parties")).containsText(hostile);
        assertThat(page.locator("main img")).hasCount(0);
        assertThat(page.title()).isNotEqualTo("owned");
    }

    @Test
    void everyPageFitsAPhone() {
        context.close();
        open(new Browser.NewContextOptions().setViewportSize(390, 800));
        String payment = (String) client.payOffUs(client.openAccount("250.00"), "SIMA", "B-200", "Bob", "1250.00").get("id");
        for (String name : List.of("overview", "desk", "payments", "accounts", "incoming", "settlement", "banks", "lab")) {
            page.navigate(url + "/console/" + name + ".html");
            assertThat(page.locator(".app.loading")).hasCount(0);
            assertThat(page.locator("h1").first()).isInViewport();
            assertThat(page.evaluate("document.documentElement.scrollWidth <= innerWidth")).as(name).isEqualTo(true);
            assertThat(page.locator("#menu-links")).isHidden();
            button("Menu").click();
            assertThat(page.locator("a[href='settlement.html']")).isInViewport();
            page.keyboard().press("Escape");
            assertThat(page.locator("#menu-links")).isHidden();
        }

        // The amount is there without scrolling sideways, and the details are not below a long list.
        page.navigate(url + "/console/payments.html?state=REJECTED");
        Locator row = page.locator("#list tr").first();
        assertThat(row.locator(".amount")).isInViewport(new LocatorAssertions.IsInViewportOptions().setRatio(1));
        row.locator("button").click();
        assertThat(page.locator("#amount")).isInViewport();
        assertThat(page.locator("#heading")).isHidden();
        assertThat(button("Back to the list")).isFocused();
        page.goBack();
        assertThat(page.locator("#heading")).isVisible();
        assertThat(page.locator("#amount")).isHidden();
        row.locator("button").click();
        button("Back to the list").click();
        assertThat(page.locator("#heading")).isVisible();
        assertThat(page).hasURL(Pattern.compile("state=REJECTED"));
        page.navigate(url + "/console/payments.html#payment-" + payment);
        assertThat(page.locator("#amount")).isInViewport();
    }

    /** A-07. Everything used to move down when the first answers arrived. */
    @Test
    void nothingMovesWhileAPageLoads() {
        client.payOffUs(client.openAccount("250.00"), "SILENT", "X-1", "Bob", "40.00");
        context.addInitScript("window.moved = 0; window.what = []; new PerformanceObserver(list => list.getEntries().forEach(e => { if (!e.hadRecentInput) {"
                + " window.moved += e.value; e.sources.forEach(s => window.what.push(s.node?.nodeName + '#' + (s.node?.id ?? '') + '.' + (s.node?.className ?? ''))); } }))"
                + ".observe({ type: 'layout-shift', buffered: true });");
        for (int width : List.of(390, 1440)) {
            page.setViewportSize(width, 900);
            for (String name : List.of("overview", "desk", "payments", "accounts", "incoming", "settlement", "banks", "lab")) {
                page.navigate(url + "/console/" + name + ".html");
                assertThat(page.locator(".app.loading")).hasCount(0);
                page.waitForTimeout(300);
                assertThat(((Number) page.evaluate("window.moved")).doubleValue()).as("%s at %d pixels: %s", name, width, page.evaluate("window.what.join()")).isLessThan(0.1);
            }
        }
    }

    /** A-19. The page used to say that it was loading for as long as Settle did not answer. */
    @Test
    void aPageThatCannotReadAnythingSaysSoAndTriesAgain() {
        for (String name : List.of("overview", "desk", "payments", "accounts", "incoming", "settlement", "banks")) {
            page.route(Pattern.compile("/(ops|payments|accounts)(/|\\?|$)"), Route::abort);
            page.navigate(url + "/console/" + name + ".html");
            assertThat(page.locator("#heading")).containsText("cannot be shown");
            assertThat(page.locator("#notice")).containsText("Settle does not answer.");
            page.unrouteAll();
            button("Try again").click();
            assertThat(page.locator("#notice")).isHidden();
            assertThat(page.locator("#heading")).not().containsText("cannot be shown");
        }
    }

    @Test
    void aPersonPaysAnAccountHereAndOneAtAnotherBank() {
        String unique = Integer.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextInt());
        long payer = open("Zola " + unique, "300.00");
        open("Yusuf " + unique, null);
        page.navigate(url + "/console/accounts.html");
        page.locator("#find").fill("zola " + unique);
        assertThat(page.locator("#found")).hasText("1 account");
        page.locator("#list button").click();
        assertThat(page.locator("#balance")).hasText("R300.00");
        page.locator("#pay-from").click();

        assertThat(page.locator("#payer")).hasValue(Long.toString(payer));
        page.locator("#payee").selectOption(new com.microsoft.playwright.options.SelectOption().setLabel("Yusuf " + unique + ", has R0.00"));
        for (String wrong : List.of("", "0.00", "-5", "1.234", "ten")) {
            page.locator("#pay-amount").fill(wrong);
            button("Check the payment").click();
            assertThat(page.locator("#make-error")).isVisible();
            assertThat(page.locator("#pay-amount")).hasAttribute("aria-invalid", "true");
        }
        page.locator("#pay-amount").fill("R 100,5");
        page.locator("#pay-reference").fill("rent " + unique);
        button("Check the payment").click();
        assertThat(page.locator("#confirm")).containsText("Yusuf " + unique);
        button("Pay R100.50").click();
        assertThat(page.locator("#outcome-title")).hasText("Paid");
        assertThat(client.balance(payer)).isEqualTo("199.50");

        button("Make a payment").click();
        page.locator("#payer").selectOption(Long.toString(payer));
        button("A customer of another bank").click();
        page.locator("#to-account").fill("B-200");
        page.locator("#pay-amount").fill("50");
        button("Check the payment").click();
        button("Pay R50.00").click();
        assertThat(page.locator("#outcome-text")).containsText("SIMA");
        assertThat(page.locator("#outcome-title")).hasText("Paid");
        assertThat(page.locator("#steps")).containsText("Cleared");

        button("Make a payment").click();
        page.locator("#payer").selectOption(Long.toString(payer));
        button("A customer of another bank").click();
        page.locator("#to-account").fill("B-404");
        page.locator("#pay-amount").fill("50");
        button("Check the payment").click();
        button("Pay R50.00").click();
        assertThat(page.locator("#outcome-title")).hasText("Not paid");
        assertThat(client.balance(payer)).isEqualTo("149.50");

        page.navigate(url + "/console/accounts.html#account-" + payer);
        assertThat(page.locator("#lines tr")).hasCount(5);
        assertThat(page.locator("#lines tr").last()).containsText("Synthetic deposit");
        assertThat(page.locator("#lines tr").nth(3)).containsText("R199.50 left");
        page.locator("#lines tr").nth(3).locator("a").click();
        assertThat(page.locator("#parties")).containsText("for rent " + unique);
    }

    /** The answer is lost after the payment was made. Pressing again is the same request, so it pays once. */
    @Test
    void aPaymentWhoseAnswerIsLostIsMadeOnce() {
        long payer = open("Lindiwe", "300.00");
        long payee = open("Musa", null);
        page.navigate(url + "/console/payments.html?from-account=" + payer);
        assertThat(page.locator("#payer")).hasValue(Long.toString(payer));
        page.locator("#payee").selectOption(Long.toString(payee));
        page.locator("#pay-amount").fill("100.00");
        button("Check the payment").click();
        List<String> keys = new ArrayList<>();
        page.route("**/payments", route -> {
            keys.add(route.request().headerValue("Idempotency-Key"));
            route.fetch();
            route.abort();
        });
        button("Pay R100.00").click();
        assertThat(page.locator("#confirm-error")).containsText("it is not known whether the payment was made");
        page.unrouteAll();
        button("Pay R100.00").click();

        assertThat(page.locator("#outcome-title")).hasText("Paid");
        assertThat(keys).hasSize(1);
        assertThat(client.balance(payer)).isEqualTo("200.00");
        assertThat(client.balance(payee)).isEqualTo("100.00");
    }

    @Test
    void longListsAreReadPageByPageAndFiltered() {
        long payer = open("Many", "100.00");
        long payee = open("Few", null);
        for (int i = 0; i < 30; i++) {
            pay(payer, payee, "1.00", "order " + i);
        }
        pay(payer, payee, "900.00", "too much");
        page.navigate(url + "/console/accounts.html#account-" + payer);
        page.locator("#its-payments").click();

        assertThat(page.locator("#account-filter")).containsText("Only payments of Many.");
        assertThat(page.locator("#list tr")).hasCount(25);
        button("Show more").click();
        assertThat(page.locator("#list tr")).hasCount(31);
        assertThat(button("Show more")).isHidden();
        page.locator("#text-filter").fill("ORDER 2");
        assertThat(page.locator("#list tr")).hasCount(11); // 2, and 20 to 29
        page.locator("#text-filter").fill("");
        page.locator("#state-filter").selectOption(new com.microsoft.playwright.options.SelectOption().setLabel("Rejected"));
        assertThat(page.locator("#list tr")).hasCount(1);
        page.reload();
        assertThat(page.locator("#list tr")).hasCount(1);
        assertThat(page.locator("#state-filter")).hasValue("REJECTED");
        button("Show all accounts").click();
        assertThat(page.locator("#account-filter")).isHidden();

        page.locator("#text-filter").fill("7f3c0c1e-52ab-4c1e-9a77-0d6a4be1c2f9");
        assertThat(page.locator("#list-error")).containsText("No payment 7f3c0c1e");
    }

    @Test
    void anOperatorSendsAnIncomingPaymentBack() {
        page.navigate(url + "/console/incoming.html");
        button("Send it once").click();
        assertThat(page.locator("#outcome-title")).hasText("Credited once");
        assertThat(page.locator("#submit")).isDisabled();
        page.locator("#operator").fill("Naledi");
        page.locator("#reason").fill("The bank asked for it back");
        button("Send it back").click();

        assertThat(page.locator("#returns")).containsText("Asked for by Naledi: The bank asked for it back");
        assertThat(page.locator("#action")).isHidden();
        // Lerato's account is not one that the simulated bank has, so the money comes back to the customer.
        assertThat(page.locator("#returns")).containsText(Pattern.compile("Returned|Not returned"));
        page.locator("#returns a").first().click();
        assertThat(page.locator("#steps")).containsText("Accepted");
    }

    private long open(String name, String deposit) {
        long account = ((Number) http.post().uri("/sim/accounts").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", name, "currency", "ZAR")).retrieve().body(Map.class).get("id")).longValue();
        if (deposit != null) {
            http.post().uri("/sim/accounts/{id}/deposits", account).header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON).body(Map.of("amount", deposit)).retrieve().toBodilessEntity();
        }
        return account;
    }

    private void pay(long payer, long payee, String amount, String reference) {
        http.post().uri("/payments").header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("payerAccountId", payer, "payeeAccountId", payee, "amount", amount, "currency", "ZAR", "reference", reference))
                .retrieve().toBodilessEntity();
    }

    @Test
    void anOperatorSignsInActsUnderThatNameAndSignsOut() {
        page.navigate(urlWithLogin + "/console/settlement.html");
        assertThat(page).hasURL(Pattern.compile("/console/login\\.html$"));

        signIn("a wrong guess");
        assertThat(page.locator("#notice")).hasText("That name and password did not match.");
        signIn("correct horse battery");
        assertThat(page).hasURL(Pattern.compile("/console/settlement\\.html"));
        assertThat(page.locator(".session")).containsText("Signed in as thandi");
        assertThat(page.locator("#operator")).hasValue("thandi");
        assertThat(page.locator("#operator")).hasAttribute("readonly", "");

        // The page keeps asking meanwhile and is told that nobody is signed in, which used to lead away from the notice.
        page.route("**/logout", route -> {
            var answer = route.fetch();
            page.waitForTimeout(5_000);
            route.fulfill(new Route.FulfillOptions().setResponse(answer));
        });
        button("Sign out").click();
        assertThat(page.locator("#notice")).hasText("You are signed out.");
        page.navigate(urlWithLogin + "/console/desk.html");
        assertThat(page).hasURL(Pattern.compile("/console/login\\.html$"));
    }

    @Test
    void aGuestLooksAroundWithoutNamesAndPaysOnlyFromTheirOwnAccounts() {
        EndToEndClient operator = new EndToEndClient(RestClient.builder().baseUrl(urlWithLogin)
                .defaultHeaders(headers -> headers.setBasicAuth("thandi", "correct horse battery")).build());
        String payment = (String) operator.payOffUs(operator.openAccount("250.00"), "SILENT", "X-77", "Bob", "40.00").get("id");
        // As if Settle had given up on it, which it otherwise does only after hours.
        databaseWithLogin.jdbc().sql("UPDATE outbox_event SET status = 'DEAD', last_error = 'gave up', finished_at = now(), next_attempt_at = NULL WHERE payment_id = ?::uuid").param(payment).update();
        page.navigate(urlWithLogin + "/console/login.html");
        button("Look around as a guest").click();

        assertThat(page).hasURL(Pattern.compile("/console/overview\\.html"));
        assertThat(page.locator(".session")).containsText("Looking around as a guest");
        assertThat(page.locator("#attention")).containsText("1 instruction given up on");
        assertThat(page.locator("#payments")).containsText("A customer to a customer of SILENT");
        assertThat(page.locator("#accounts")).containsText("You have not opened an account in this visit.");
        page.locator("a[href='banks.html']").first().click();
        assertThat(page.locator("#banks")).containsText("Unreachable bank (SILENT)");
        assertThat(page.locator("#control")).isHidden();
        assertThat(page.locator("#central")).isHidden();
        page.locator("a[href='desk.html']").click();
        assertThat(page.locator("#parties")).hasText("A customer to a customer of SILENT");
        assertThat(page.locator("#info-title")).hasText("Waits for an operator");
        assertThat(page.locator("#action")).isHidden();
        assertThat(page.locator("body")).not().containsText("X-77");

        page.locator("a[href='incoming.html']").click();
        assertThat(page.locator("#payments")).containsText("No bank has sent a payment yet.");
        assertThat(page.locator("#try")).isHidden();
        assertThat(page.locator("#search")).isHidden();
        page.locator("a[href='settlement.html']").click();
        assertThat(page.locator("#heading")).hasText("No difference to explain");
        page.locator("a[href='payments.html']").click();
        assertThat(page.locator("#list")).containsText("A customer to a customer of SILENT");
        button("Make a payment").click();
        button("Open two demo accounts").click();
        page.locator("#pay-amount").fill("75.00");
        button("Check the payment").click();
        button("Pay R75.00").click();
        assertThat(page.locator("#outcome-text")).hasText("R75.00 moved to Sipho.");
        page.locator("a[href='accounts.html']").click();
        assertThat(page.locator("#list button")).hasCount(2);
        assertThat(page.locator("#list")).containsText("R925.00");

        page.locator("#menu-links a[href='lab.html']").click();
        page.locator("#bank").selectOption("SIMT");
        assertThat(button("Crash the bank")).containsText("Only an operator can stop a bank");
        assertThat(button("Crash the bank")).isDisabled();
        button("Lose the answer").click();
        assertThat(page.locator("#verdict")).hasText("Paid once");
        assertThat(page.locator("#chart")).containsText("Unknown. No refund yet.");
        assertThat(page.locator("a[href='/swagger-ui.html']")).hasCount(1);

        button("Sign in").click();
        signIn("correct horse battery");
        assertThat(page.locator(".session")).containsText("Signed in as thandi");
        page.locator("a[href='desk.html']").first().click();
        assertThat(page.locator("#parties")).containsText("SILENT X-77");
        assertThat(page.locator("#action-title")).hasText("Send it again?");
    }

    @Test
    void theOverviewSaysWhatHappenedAndLeadsToIt() {
        client.payOffUs(client.openAccount("250.00"), "SIMA", "B-200", "Bob", "40.25");
        page.navigate(url + "/console/overview.html");

        assertThat(page.locator("#tiles li")).hasCount(4);
        assertThat(page.locator("#banks")).containsText("Simulated bank (SIMA)");
        assertThat(page.locator("#banks li").filter(new Locator.FilterOptions().setHasText("SILENT"))).containsText("Does not answer. Payments to it wait.");
        Locator row = page.locator("#payments tr").filter(new Locator.FilterOptions().setHasText("R40.25")).first();
        assertThat(row.locator(".pill")).hasText(Pattern.compile("Cleared|Settled"));
        row.locator("button").click();
        assertThat(page).hasURL(Pattern.compile("/console/payments\\.html#payment-"));
        assertThat(page.locator("#amount")).hasText("R40.25");

        page.navigate(url + "/console/overview.html");
        page.getByText("Make a payment").click();
        assertThat(page.locator("#make")).isVisible();
    }

    /** From outside, this is what a bank does that stops for an hour. */
    @Test
    void anOperatorTakesABankDownAndPutsItBack() {
        page.navigate(url + "/console/banks.html#SIMB");
        assertThat(page.locator("#state")).hasText("Answers");
        page.locator("#scenario").selectOption("BANK_DOWN");
        page.locator("#set").click();
        assertThat(page.locator("#state")).hasText("Told to fail");

        long payer = client.openAccount("250.00");
        String payment = (String) client.payOffUs(payer, "SIMB", "B-200", "Bob", "60.00").get("id");
        assertThat(page.locator("#messages")).containsText("It answered with an error");
        assertThat(client.paymentState(payment)).isIn("ACCEPTED", "UNKNOWN");
        assertThat(client.balance(payer)).as("nobody is refunded on a guess").isEqualTo("190.00");

        page.locator("#scenario").selectOption("NORMAL");
        page.locator("#set").click();
        assertThat(page.locator("#state")).hasText("Answers");
        Await.until(Duration.ofSeconds(20), () -> List.of("CLEARED", "SETTLED", "REVERSED").contains(client.paymentState(payment)));
        page.locator("#messages a[href$='" + payment + "']").first().click();
        assertThat(page.locator("#amount")).hasText("R60.00");
    }

    @Test
    void theLabShowsWhatWasExpectedAndWhatHappenedToTheLedger() {
        page.navigate(url + "/console/lab.html");
        button("Put it out of order").click();

        assertThat(page.locator("#expected")).hasText("Expected: the payment ends cleared, and the bank has paid it once.");
        assertThat(page.locator("#verdict")).hasText("Paid once", new LocatorAssertions.HasTextOptions().setTimeout(30_000));
        assertThat(page.locator("#as-expected")).hasText("As expected.");
        assertThat(page.locator("#chart .lost").first()).isVisible();
        assertThat(page.locator("#entries")).containsText("Accepted entry");
        assertThat(page.locator("#entries")).containsText("Cleared entry");
        assertThat(page.locator("#checks")).containsText("No payment applied twice");
    }

    /** F-24. No bank has heard of the payment, so it can go back to the payer at once. */
    @Test
    void anOperatorRefundsAPaymentThatWasNeverSent() {
        ParticipantRegistry participants = settle.getBean(ParticipantRegistry.class);
        participants.upsert("BROKEN", "Bank that left", "http://localhost:1");
        long payer = client.openAccount("250.00");
        UUID payment = settle.getBean(TransactionRunner.class).run(status -> {
            UUID accepted = settle.getBean(PaymentService.class).submit(SubmitPayment.offUs(new AccountId(payer),
                    new Beneficiary("BROKEN", "X-1", "Bob"), Money.of(4_000, Currency.getInstance("ZAR")), null)).id();
            participants.upsert("BROKEN", "Bank that left", "http://not a url"); // no instruction can be written for it
            return accepted;
        });
        database.jdbc().sql("UPDATE outbox_event SET status = 'DEAD', last_error = 'gave up', finished_at = now(), next_attempt_at = NULL WHERE payment_id = ?::uuid").param(payment).update();
        page.navigate(url + "/console/desk.html#payment-" + payment);

        assertThat(page.locator("#action-title")).hasText("It was never sent");
        page.locator("#operator").fill("Naledi");
        page.locator("#reason").fill("The bank left the scheme");
        assertThat(page.locator("#submit")).isDisabled();
        page.locator("#choice button[value=REVERSED]").click();
        button("Refund R40.00").click();

        assertThat(page.locator("#state")).hasText("Reversed");
        assertThat(client.balance(payer)).isEqualTo("250.00");
    }

    private void signIn(String password) {
        page.locator("#username").fill("thandi");
        page.locator("#password").fill(password);
        page.locator("#login button[type=submit]").click();
    }

    private Locator button(String name) {
        return page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(name));
    }
}
