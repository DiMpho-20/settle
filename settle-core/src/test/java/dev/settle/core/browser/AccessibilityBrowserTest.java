package dev.settle.core.browser;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

import com.deque.html.axecore.playwright.AxeBuilder;
import com.deque.html.axecore.results.AxeResults;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.ReducedMotion;
import dev.settle.core.SettleApplication;
import dev.settle.core.api.EndToEndClient;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.client.RestClient;

/**
 * Every page against the rules of WCAG 2.2, levels A and AA, that a program can check: contrast, names of
 * fields and buttons, headings, tables. It cannot tell whether a text makes sense. Runs with {@code -Pbrowser}.
 */
@Tag("browser")
class AccessibilityBrowserTest {

    private static final List<String> RULES = List.of("wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa");

    static IsolatedDatabase database;
    static ConfigurableApplicationContext settle;
    static String url;
    static Playwright playwright;
    static Browser chrome;

    @BeforeAll
    static void start() {
        database = IsolatedDatabase.create(2);
        settle = new SpringApplicationBuilder(SettleApplication.class).run("--server.port=0",
                "--spring.datasource.url=" + PostgresTestcontainer.jdbcUrl(database.name()),
                "--settle.security.enabled=true",
                "--settle.security.operator-username=operator",
                "--settle.security.operator-password=correct horse battery",
                "--settle.security.participant-token=bank-secret",
                "--settle.security.guest.enabled=true",
                "--settle.switch.participants[0].code=SIMA",
                "--settle.switch.participants[0].base-url=http://localhost:1");
        url = "http://localhost:" + settle.getEnvironment().getProperty("local.server.port");
        EndToEndClient operator = new EndToEndClient(RestClient.builder().baseUrl(url)
                .defaultHeaders(headers -> headers.setBasicAuth("operator", "correct horse battery")).build());
        operator.payOffUs(operator.openAccount("250.00"), "SIMA", "B-100", "Bob", "40.00");
        playwright = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
        String installed = System.getenv("SETTLE_BROWSER");
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions();
        chrome = playwright.chromium().launch(installed == null ? options.setChannel("chrome") : options.setExecutablePath(Path.of(installed)));
    }

    @AfterAll
    static void stop() {
        playwright.close();
        settle.close();
        database.close();
    }

    @ParameterizedTest(name = "{0} pixels wide")
    @ValueSource(ints = {1440, 768, 390})
    void everyPageKeepsTheRules(int width) {
        try (BrowserContext context = chrome.newContext(new Browser.NewContextOptions().setViewportSize(width, 900).setReducedMotion(ReducedMotion.REDUCE)
                .setBypassCSP(true))) { // the rules are a script, which the pages would refuse
            Page page = context.newPage();
            for (String open : List.of("/", "/home/sign-up.html", "/console/login.html", "/nowhere.html")) {
                page.navigate(url + open);
                check(page, width);
            }

            page.navigate(url + "/home/sign-up.html");
            page.locator("#firstName").fill("Thandi");
            page.locator("#email").fill(UUID.randomUUID() + "@example.com");
            page.locator("#password").fill("a short sentence works well");
            page.locator("#create").click();
            page.locator("#go").click();
            assertThat(page.locator("#balance")).hasText("R1,000.00");
            check(page, width);
            for (String view : List.of("Statement", "Profile", "Money")) {
                page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName(view)).click();
                check(page, width);
            }
            page.locator("#to").fill("B-100");
            page.locator("#amount").fill("10");
            page.locator("#review").click();
            check(page, width);
            page.locator("#pay").click();
            page.locator("button.open").first().click();
            assertThat(page.locator("#details")).isVisible();
            check(page, width);
            page.locator("#close").click();
            page.locator("button:has-text('Log out'), a:has-text('Log out')").first().click();

            page.locator("#username").fill("operator");
            page.locator("#password").fill("correct horse battery");
            page.locator("#login button[type=submit]").click();
            assertThat(page.locator("#tiles li")).hasCount(4);
            for (String name : List.of("overview", "desk", "payments", "payments.html#new", "accounts", "incoming", "settlement", "banks", "lab")) {
                page.navigate(url + "/console/" + (name.contains(".") ? name : name + ".html"));
                assertThat(page.locator(".app.loading")).hasCount(0);
                check(page, width);
            }
            page.navigate(url + "/console/payments.html");
            page.locator("#list button").first().click();
            assertThat(page.locator("#amount")).isVisible();
            check(page, width);
        }
    }

    private static void check(Page page, int width) {
        AxeResults results = new AxeBuilder(page).withTags(RULES).analyze();
        assertThat(results.getPasses()).as("rules that ran on " + page.url()).hasSizeGreaterThan(10);
        assertThat(results.getViolations()).as("%s at %d pixels", page.url(), width)
                .extracting(rule -> rule.getId() + " " + rule.getNodes().stream().map(node -> node.getTarget() + " " + node.getFailureSummary()).toList()).isEmpty();
        assertThat((int) page.evaluate("document.documentElement.scrollWidth")).as("nothing is cut off at " + page.url()).isLessThanOrEqualTo(width);
    }
}
