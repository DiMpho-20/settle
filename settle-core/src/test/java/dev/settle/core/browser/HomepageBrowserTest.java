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
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.ReducedMotion;
import dev.settle.core.SettleApplication;
import dev.settle.core.support.Await;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The homepage and the login page, as a visitor uses them. The page's clock is set by hand, so that
 * seconds of animation take no time and always end the same way.
 *
 * <p>Runs with {@code -Pbrowser}, like {@link ConsoleBrowserTest}.
 */
@Tag("browser")
class HomepageBrowserTest {

    static final String ALL_UP = "Everything is up. Press a button, or click a bank.";

    static IsolatedDatabase database;
    static ConfigurableApplicationContext settle;
    static String url;
    static Playwright playwright;
    static Browser chrome;

    BrowserContext context;
    Page page;
    final List<String> problems = new ArrayList<>();
    final Set<String> requests = new TreeSet<>();
    String test;

    @BeforeAll
    static void start() {
        database = IsolatedDatabase.create(2);
        settle = new SpringApplicationBuilder(SettleApplication.class).run("--server.port=0",
                "--spring.datasource.url=" + PostgresTestcontainer.jdbcUrl(database.name()),
                "--settle.security.enabled=true",
                "--settle.security.operator-username=thandi",
                "--settle.security.operator-password=correct horse battery",
                "--settle.security.participant-token=bank-secret",
                "--settle.security.guest.enabled=true");
        url = "http://localhost:" + settle.getEnvironment().getProperty("local.server.port");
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

    @BeforeEach
    void openBrowser(TestInfo info) {
        test = info.getTestMethod().orElseThrow().getName();
        open(new Browser.NewContextOptions().setViewportSize(1440, 900));
    }

    private void open(Browser.NewContextOptions options) {
        if (context != null) {
            context.close();
        }
        context = chrome.newContext(options);
        page = context.newPage();
        page.onPageError(problems::add);
        page.onConsoleMessage(message -> {
            if (message.type().equals("error")) { // also what the Content-Security-Policy refuses
                problems.add(message.text());
            }
        });
        page.onRequest(request -> requests.add(request.method() + " " + URI.create(request.url()).getPath()));
    }

    /** Opens the page with a clock that stands still until {@link #pass} moves it. */
    private void visit() {
        page.clock().install();
        page.navigate(url + "/");
        page.clock().pauseAt(System.currentTimeMillis() + 60_000);
        assertThat(page.locator("h1")).hasText("Kill the bank.Lose nothing.");
    }

    private void pass(int seconds) {
        page.clock().runFor(seconds * 1000L);
    }

    @AfterEach
    void nothingBroke() {
        page.screenshot(new Page.ScreenshotOptions().setPath(ConsoleBrowserTest.SCREENSHOTS.resolve("home-" + test + ".png")).setFullPage(true));
        context.close();
        assertThat(problems).isEmpty();
    }

    @Test
    void theDemoRunsUntilTheVisitorTakesOver() {
        visit();
        boolean failed = false;
        for (int second = 0; second < 30 && !failed; second++) {
            pass(1);
            failed = status().textContent().equals("SIMA is down. The money waits. Nobody is refunded on a guess.");
        }
        assertThat(failed).as("the demo stops a bank by itself").isTrue();
        assertThat(status()).hasAttribute("aria-live", "off");

        button("Revive SIMA").click();
        assertThat(status()).hasText(ALL_UP);
        assertThat(status()).hasAttribute("aria-live", "polite");
        for (int second = 0; second < 30; second++) {
            pass(1);
            assertThat(status().textContent()).as("nothing happens by itself any more").isEqualTo(ALL_UP);
        }
    }

    @Test
    void paymentsWaitForWhateverIsDownAndAreClearedAfterwards() {
        visit();
        takeOver();
        for (String name : List.of("SIMA", "SIMB", "Settle")) {
            button("Kill " + name).click();
            assertThat(status()).containsText(name + " is down.");
            pass(6);
            assertThat(number("waiting")).as("waiting for " + name).isPositive();
            int cleared = number("cleared");
            button("Revive " + name).click();
            pass(12);
            assertThat(number("waiting")).as("nothing waits once " + name + " is back").isZero();
            assertThat(number("cleared")).isGreaterThan(cleared);
        }
        button("Kill SIMA").click();
        button("Kill SIMB").click();
        button("Kill Settle").click();
        assertThat(status()).hasText("SIMA, SIMB and Settle are down. The money waits. Nobody is refunded on a guess.");
        assertThat(page.locator("#twice")).hasText("0");
    }

    @Test
    void aClickOnABankStopsIt() {
        visit();
        takeOver();
        clickCanvas(0.2, 0.83);
        assertThat(status()).containsText("SIMA is down.");
        clickCanvas(0.8, 0.83);
        assertThat(status()).containsText("SIMA and SIMB are down.");
        clickCanvas(0.2, 0.83);
        clickCanvas(0.8, 0.83);
        clickCanvas(0.5, 0.575);
        assertThat(status()).containsText("Settle is down.");
        clickCanvas(0.02, 0.5);
        assertThat(status()).containsText("Settle is down.");
    }

    @Test
    void fiveCopiesAreExplainedAlsoWhenThePictureWasPaused() {
        visit();
        takeOver();
        button("Pause").click();
        button("Send one payment 5 times").click();

        assertThat(status()).hasText("Five copies of one payment. Settle pays once and gives every copy the same answer.");
        assertThat(page.locator("#card")).hasClass(Pattern.compile("copies"));
        assertThat(button("Pause")).isVisible();
        pass(8);
        assertThat(status()).hasText(ALL_UP);
        assertThat(page.locator("#card")).not().hasClass(Pattern.compile("copies"));
    }

    @Test
    void aPausedPictureStandsStillButStillShowsWhatIsDown() {
        visit();
        takeOver();
        pass(2);
        button("Pause").click();
        String before = picture();
        int cleared = number("cleared");
        pass(5);
        assertThat(picture()).isEqualTo(before);
        assertThat(number("cleared")).isEqualTo(cleared);

        button("Kill SIMB").click();
        assertThat(picture()).as("SIMB is red").isNotEqualTo(before);

        button("Play").click();
        pass(5);
        assertThat(number("waiting")).isPositive();
    }

    @Test
    void withReducedMotionNothingMovesAndEverythingCanStillBeTried() {
        open(new Browser.NewContextOptions().setViewportSize(1440, 900).setReducedMotion(ReducedMotion.REDUCE));
        visit();
        String before = picture();
        pass(10);
        assertThat(picture()).isEqualTo(before);
        assertThat(status()).hasText(ALL_UP);
        assertThat(page.locator("#pause")).isHidden();

        button("Kill SIMA").click();
        assertThat(number("waiting")).isPositive();
        assertThat(picture()).isNotEqualTo(before);
        button("Send one payment 5 times").click();
        assertThat(status()).containsText("Five copies");
    }

    /** Drawing what nobody sees costs battery. */
    @Test
    void nothingIsDrawnWhileThePictureIsOutOfSight() {
        page.addInitScript("""
                window.cleared = 0;
                const clear = CanvasRenderingContext2D.prototype.clearRect;
                CanvasRenderingContext2D.prototype.clearRect = function (...box) { window.cleared++; clear.apply(this, box); };
                """);
        page.navigate(url + "/");
        awaitMoreThan(20);
        page.locator("footer").scrollIntoViewIfNeeded();
        page.waitForTimeout(500);
        int drawn = (int) page.evaluate("window.cleared");
        page.waitForTimeout(1000);
        assertThat((int) page.evaluate("window.cleared")).isEqualTo(drawn);

        page.locator("h1").scrollIntoViewIfNeeded();
        awaitMoreThan(drawn + 20);
    }

    @Test
    void thePageAsksSettleOnlyWhetherGuestsAreLetIn() {
        visit();
        takeOver();
        button("Kill SIMA").click();
        button("Send one payment 5 times").click();
        pass(10);
        assertThat(page.locator("#guest")).isVisible();
        assertThat(requests).containsExactlyInAnyOrder("GET /", "GET /home/home.css", "GET /home/home.js", "GET /home/flow.js",
                "GET /console/schibsted-grotesk.woff2", "GET /login/options");
    }

    @Test
    void theLinksLeadSomewhere() {
        page.route("**/login/options", route -> route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody("{\"guest\":false}")));
        visit();
        assertThat(page.locator(".turn a >> visible=true")).hasText(new String[] {"Create an account", "Run it yourself"});
        assertThat(page.getByText("See how it was tested")).hasAttribute("href", "https://settle-docs.netlify.app/design/chaos-testing/#results");
        page.unroute("**/login/options");

        page.navigate(url + "/");
        page.getByText("Look around as a guest").click();
        assertThat(button("Look around as a guest")).isVisible();
        page.navigate(url + "/");
        page.getByText("Log in", new Page.GetByTextOptions().setExact(true)).click();
        assertThat(page).hasURL(url + "/console/login.html");
        for (String way : List.of("Sign up", "Create an account")) {
            page.navigate(url + "/");
            page.getByText(way, new Page.GetByTextOptions().setExact(true)).click();
            assertThat(page).hasURL(url + "/home/sign-up.html");
            assertThat(page.locator("h1:visible")).hasText("Plant your first R1,000.");
        }
    }

    @Test
    void aNarrowPhoneAndAKeyboardAreEnough() {
        open(new Browser.NewContextOptions().setViewportSize(360, 740));
        visit();
        assertThat((int) page.evaluate("document.documentElement.scrollWidth")).as("nothing is cut off").isEqualTo(360);
        List<String> reached = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            page.keyboard().press("Tab");
            reached.add((String) page.evaluate("document.activeElement.innerText.trim()"));
            if (reached.getLast().equals("Kill SIMB")) {
                page.keyboard().press("Enter");
            }
            assertThat((String) page.evaluate("document.activeElement === document.body ? 'solid' : getComputedStyle(document.activeElement).outlineStyle"))
                    .as("the outline of " + reached.getLast()).isEqualTo("solid");
        }
        assertThat(status()).containsText("SIMB");
        assertThat(reached).contains("Log in", "Kill SIMA", "Kill SIMB", "Kill Settle", "Send one payment 5 times", "Pause",
                "See how it was tested", "Failure lab", "Run it yourself", "Look around as a guest", "Documentation", "Source code");
        assertThat(reached.subList(0, 3)).as("what the page offers first").containsExactly("Settle", "Log in", "Sign up");
    }

    @Test
    void theFlowerOpensWithTheFormAndWhatIsTypedStaysInIt() {
        open(new Browser.NewContextOptions().setViewportSize(1440, 900).setReducedMotion(ReducedMotion.REDUCE));
        page.navigate(url + "/console/login.html");
        assertThat(page.locator("#guest")).isVisible();
        page.evaluate("document.fonts.ready.then(() => null)");
        String closed = flower();
        requests.clear();
        page.locator("#username").fill("thandi");
        String half = flower();
        page.locator("#password").fill("a secret of mine");
        assertThat(half).isNotEqualTo(closed);
        String open = flower();
        assertThat(open).isNotEqualTo(half);
        assertThat(requests).as("nothing is sent while somebody types").isEmpty();
        assertThat((int) page.evaluate("localStorage.length + sessionStorage.length")).isZero();

        page.locator("#username").fill("abcdef");
        page.locator("#password").fill("0123456789012345");
        assertThat(flower()).as("only the lengths count").isEqualTo(open);
    }

    @Test
    void theLoginPageSaysWhatIsWrong() {
        open(new Browser.NewContextOptions().setViewportSize(360, 740));
        page.navigate(url + "/console/login.html");
        assertThat((int) page.evaluate("document.documentElement.scrollWidth")).isEqualTo(360);
        button("Log in").click();
        assertThat(page.locator("#notice")).hasText("Enter your email or user name.");
        assertThat(page.locator("#username")).isFocused();
        page.locator("#username").fill("thandi");
        button("Log in").click();
        assertThat(page.locator("#notice")).hasText("Enter your password.");

        page.locator("#password").fill("not the password");
        button("Show password").click();
        assertThat(page.locator("#password")).hasAttribute("type", "text");
        button("Hide password").click();
        assertThat(page.locator("#password")).hasAttribute("type", "password");
        button("Log in").click();
        assertThat(page.locator("#notice")).hasText("That name and password did not match.");

        page.route("**/login", route -> route.fulfill(new Route.FulfillOptions().setStatus(429).setHeaders(Map.of("Retry-After", "4"))));
        button("Log in").click();
        assertThat(page.locator("#notice")).hasText("Too many failed attempts. Try again in 4 s.");
        problems.removeIf(problem -> problem.contains("429")); // the browser's own note about it
        page.unroute("**/login");
        page.route("**/login", Route::abort);
        button("Log in").click();
        assertThat(page.locator("#notice")).hasText("Settle does not answer. Is it running?");
        problems.removeIf(problem -> problem.contains("ERR_FAILED"));
    }

    /** Playwright's own waitForFunction needs eval(), which the page's Content-Security-Policy refuses. */
    private void awaitMoreThan(int drawn) {
        Await.until(() -> (int) page.evaluate("window.cleared") > drawn);
    }

    /** Ends the demo with everything up. */
    private void takeOver() {
        button("Kill Settle").click();
        button("Revive Settle").click();
        for (String bank : List.of("SIMA", "SIMB")) {
            if (button("Revive " + bank).isVisible()) {
                button("Revive " + bank).click();
            }
        }
        assertThat(status()).hasText(ALL_UP);
    }

    private void clickCanvas(double x, double y) {
        var box = page.locator("#flow").boundingBox();
        page.locator("#flow").click(new Locator.ClickOptions().setPosition(box.width * x, box.height * y));
    }

    private int number(String id) {
        return Integer.parseInt(page.locator("#" + id).textContent().replace(",", ""));
    }

    private String picture() {
        return (String) page.evaluate("document.getElementById('flow').toDataURL()");
    }

    private String flower() {
        return (String) page.evaluate("document.getElementById('flower').toDataURL()");
    }

    private Locator status() {
        return page.locator("#status");
    }

    private Locator button(String name) {
        return page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(name));
    }
}
