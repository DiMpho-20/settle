package dev.settle.core.browser;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.assertions.PlaywrightAssertions;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.ReducedMotion;
import dev.settle.core.SettleApplication;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.SimulatedBankProcess;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/**
 * Everything one person can do here, in one go and with the login on, against a bank that is a process of its
 * own: from the homepage to logging out, with the operator beside them for what only an operator may do.
 * Runs with {@code -Pbrowser}.
 */
@Tag("browser")
class FullJourneyBrowserTest {

    private static final String PASSWORD = "a short sentence works well";
    private static final String OPERATORS = "correct horse battery";

    @TempDir static Path directory;
    static IsolatedDatabase database;
    static ConfigurableApplicationContext settle;
    static SimulatedBankProcess bank;
    static RestClient asOperator;
    static String url;
    static Playwright playwright;
    static Browser chrome;

    final List<BrowserContext> open = new ArrayList<>();
    final List<String> problems = new ArrayList<>();

    @BeforeAll
    static void start() {
        database = IsolatedDatabase.create(2);
        settle = new SpringApplicationBuilder(SettleApplication.class).run("--server.port=0",
                "--spring.datasource.url=" + PostgresTestcontainer.jdbcUrl(database.name()),
                "--settle.security.enabled=true",
                "--settle.security.operator-username=operator",
                "--settle.security.operator-password=" + OPERATORS,
                "--settle.security.participant-token=bank-secret",
                "--settle.security.guest.enabled=true",
                "--settle.settlement.cycle-length=3s",
                "--settle.settlement.poll-interval=200ms",
                "--settle.reconciliation.poll-interval=200ms",
                "--settle.switch.request-timeout=500ms",
                "--settle.switch.participants[0].code=SIMA",
                "--settle.switch.participants[0].base-url=http://localhost:1");
        url = "http://localhost:" + settle.getEnvironment().getProperty("local.server.port");
        bank = new SimulatedBankProcess("SIMA", List.of("B-100", "B-200"), directory.resolve("bank.jsonl"), url).with("sim.settle-token", "bank-secret").start();
        settle.getBean(ParticipantRegistry.class).upsert("SIMA", "Simulated Bank A", bank.url());
        asOperator = RestClient.builder().baseUrl(url).defaultHeaders(headers -> headers.setBasicAuth("operator", OPERATORS)).build();
        playwright = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
        String installed = System.getenv("SETTLE_BROWSER");
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions();
        chrome = playwright.chromium().launch(installed == null ? options.setChannel("chrome") : options.setExecutablePath(Path.of(installed)));
        PlaywrightAssertions.setDefaultAssertionTimeout(15_000);
    }

    @AfterAll
    static void stop() {
        playwright.close();
        settle.close();
        bank.close();
        database.close();
    }

    private Page visitor(int width) {
        BrowserContext context = chrome.newContext(new Browser.NewContextOptions().setViewportSize(width, 850).setReducedMotion(ReducedMotion.REDUCE));
        open.add(context);
        Page page = context.newPage();
        page.onPageError(problems::add);
        page.onConsoleMessage(message -> {
            if (message.type().equals("error") && !message.text().startsWith("Failed to load resource")) {
                problems.add(message.text());
            }
        });
        return page;
    }

    @AfterEach
    void nothingBroke() {
        for (int i = 0; i < open.size(); i++) {
            open.get(i).pages().getFirst().screenshot(new Page.ScreenshotOptions().setPath(ConsoleBrowserTest.SCREENSHOTS.resolve("journey-" + i + ".png")).setFullPage(true));
            open.get(i).close();
        }
        assertThat(problems).isEmpty();
    }

    @ParameterizedTest(name = "{0} pixels wide")
    @ValueSource(ints = {1280, 390})
    void fromTheHomepageToLoggingOut(int width) {
        Page page = visitor(width);
        String email = UUID.randomUUID() + "@example.com";

        // 1 to 4: homepage, sign-up, and a login that works
        page.navigate(url + "/");
        fits(page, width);
        page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Sign up")).first().click();
        page.locator("#firstName").fill("Nandi");
        page.locator("#email").fill(email);
        page.locator("#password").fill("short");
        button(page, "Create account").click();
        assertThat(page.locator("#notice")).isVisible();
        page.locator("#password").fill(PASSWORD);
        button(page, "Create account").click();
        assertThat(page.locator("h1:visible")).hasText("It’s blooming, Nandi.");
        page.locator("#go").click();
        assertThat(page.locator("#balance")).hasText("R1,000.00");
        button(page, "Log out").click();
        logIn(page, email, PASSWORD);
        assertThat(page).hasURL(url + "/account/index.html");

        // 5 and 6: their account
        assertThat(page.locator("h1:visible")).hasText("Hello, Nandi.");
        String number = page.locator("#number").textContent();
        fits(page, width);

        // 7 to 11: a payment, in the list, with its details and history, and on the statement
        send(page, "B-100", "125.50", "Lunch");
        assertThat(page.locator("#notice")).containsText("R125.50");
        assertThat(page.locator("#balance")).hasText("R874.50");
        Locator first = page.locator("#payments li").first();
        assertThat(first).containsText("Lunch");
        assertThat(first).containsText("Arrived");
        button(page, "To B-100 at Simulated Bank A").click();
        assertThat(page.locator("#sum")).hasText("−R125.50");
        assertThat(page.locator("#steps")).containsText("Simulated Bank A has paid it out.");
        assertThat(page.locator("#entries")).containsText("Your account");
        page.locator("#close").click();
        page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Statement")).click();
        assertThat(page.locator("#movements tr")).hasCount(2);
        assertThat(page.locator("#movements tr").first()).containsText("R874.50");
        fits(page, width);
        page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Money")).click();

        // 12: what cannot be right is not sent
        page.locator("#to").fill("B-100");
        page.locator("#amount").fill("-5");
        button(page, "Check the payment").click();
        assertThat(page.locator("#check")).isHidden();
        assertThat(page.locator("#amount")).isFocused();

        // 13: pressed twice, paid once
        page.locator("#amount").fill("10");
        page.locator("#note").fill("Twice");
        button(page, "Check the payment").click();
        page.evaluate("const pay = document.getElementById('pay'); pay.click(); pay.click()");
        assertThat(page.locator("#balance")).hasText("R864.50");
        assertThat(page.locator("#payments li")).hasCount(3);

        // 14: more than there is
        send(page, "B-100", "5000", "");
        assertThat(page.locator("#notice")).hasText("Not sent: you do not have enough.");
        assertThat(page.locator("#balance")).hasText("R864.50");
        // and to an account that the bank does not have: the money comes back
        send(page, "B-999", "40", "");
        assertThat(page.locator("#payments li").first()).containsText("Came back");
        assertThat(page.locator("#balance")).hasText("R864.50");

        // 15: another bank pays this customer
        String reference = "salary-" + UUID.randomUUID();
        asOperator.post().uri("/sim/banks/SIMA/payments").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("creditorAccount", number, "amount", "300.00", "debtorName", "Lerato", "endToEndId", reference)).retrieve().toBodilessEntity();
        assertThat(page.locator("#balance")).hasText("R1,164.50");

        // 16 and 17: an operator finds it, sends it back, and sees the day settled
        Page operator = visitor(width);
        operator.navigate(url + "/console/incoming.html");
        logIn(operator, "operator", OPERATORS);
        assertThat(operator).hasURL(Pattern.compile("/console/incoming\\.html"));
        operator.locator("#reference").fill(reference);
        button(operator, "Find").click();
        assertThat(operator.locator("#amount")).hasText("R300.00");
        operator.locator("#reason").fill("The bank asked for it back");
        button(operator, "Send it back").click();
        assertThat(operator.locator("#returns")).containsText("The bank asked for it back");
        assertThat(operator.locator("#state")).hasText("Settled");
        operator.locator("#to-cycle").click();
        assertThat(operator).hasURL(Pattern.compile("/console/settlement\\.html#cycle-\\d+"));
        assertThat(operator.locator("#banks")).containsText("SIMA booked");
        fits(operator, width);

        // 18 and 19: the customer breaks the bank, and it recovers
        page.locator("#explore").click();
        assertThat(page).hasURL(url + "/console/overview.html");
        fits(page, width);
        page.navigate(url + "/console/lab.html");
        runs(page, "Lose the answer", "Paid once");
        runs(page, "Put it out of order", "Paid once");
        assertThat(page.locator("#as-expected")).hasText("As expected.");
        assertThat(button(page, "Crash the bank")).isDisabled();

        // 20: the books still agree
        operator.navigate(url + "/console/overview.html");
        assertThat(operator.locator("#banks")).containsText("Simulated Bank A (SIMA)");
        assertThat((List<?>) asOperator.get().uri("/ops/invariants").retrieve().body(Map.class).get("violations")).isEmpty();

        // 21 and 22: out, and nothing is left open
        page.navigate(url + "/account/index.html");
        button(page, "Log out").click();
        assertThat(page.locator("#notice")).hasText("You are signed out.");
        for (String closed : List.of("/account/index.html", "/console/overview.html", "/console/payments.html")) {
            page.navigate(url + closed);
            assertThat(page).hasURL(Pattern.compile("/console/login\\.html"));
        }
        assertThat(page.request().get(url + "/me", com.microsoft.playwright.options.RequestOptions.create().setHeader("X-Requested-With", "fetch")).status()).isEqualTo(401);
    }

    private static void logIn(Page page, String name, String password) {
        page.locator("#username").fill(name);
        page.locator("#password").fill(password);
        page.locator("#login button[type=submit]").click();
    }

    private static void send(Page page, String to, String amount, String note) {
        page.locator("#to").fill(to);
        page.locator("#amount").fill(amount);
        page.locator("#note").fill(note);
        button(page, "Check the payment").click();
        page.locator("#pay").click();
    }

    private static void runs(Page page, String failure, String end) {
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(failure)).click();
        assertThat(page.locator("#verdict")).hasText("Running");
        assertThat(page.locator("#verdict")).hasText(end, new LocatorAssertions.HasTextOptions().setTimeout(40_000));
        assertThat(page.locator("#expected")).containsText("the bank has paid it once");
        assertThat(page.locator("#entries")).containsText("Cleared");
    }

    private static void fits(Page page, int width) {
        assertThat((int) page.evaluate("document.documentElement.scrollWidth")).as("nothing is cut off at " + page.url()).isLessThanOrEqualTo(width);
    }

    private static Locator button(Page page, String name) {
        return page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(name));
    }
}
