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
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** Somebody new signs up, logs in, sends money and leaves again. Runs with {@code -Pbrowser}. */
@Tag("browser")
class CustomerBrowserTest {

    static final String PASSWORD = "a short sentence works well";

    static IsolatedDatabase database;
    static ConfigurableApplicationContext settle;
    static String url;
    static Playwright playwright;
    static Browser chrome;

    BrowserContext context;
    Page page;
    final List<String> problems = new ArrayList<>();
    String test;
    String email;

    @BeforeAll
    static void start() {
        database = IsolatedDatabase.create(2);
        settle = new SpringApplicationBuilder(SettleApplication.class).run("--server.port=0",
                "--spring.datasource.url=" + PostgresTestcontainer.jdbcUrl(database.name()),
                "--settle.security.enabled=true",
                "--settle.security.operator-username=operator",
                "--settle.security.operator-password=correct horse battery",
                "--settle.security.participant-token=bank-secret",
                "--settle.sign-up.per-hour-and-address=100",
                "--settle.switch.participants[0].code=SIMA",
                "--settle.switch.participants[0].name=Simulated Bank A",
                "--settle.switch.participants[0].base-url=http://localhost:1");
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
        email = UUID.randomUUID() + "@example.com";
        open(new Browser.NewContextOptions().setViewportSize(1440, 900).setReducedMotion(ReducedMotion.REDUCE));
    }

    private void open(Browser.NewContextOptions options) {
        if (context != null) {
            context.close();
        }
        context = chrome.newContext(options);
        page = context.newPage();
        page.onPageError(problems::add);
        page.onConsoleMessage(message -> {
            // The browser notes every refused request. Anything else, also what the Content-Security-Policy refuses, is a fault.
            if (message.type().equals("error") && !message.text().startsWith("Failed to load resource")) {
                problems.add(message.text());
            }
        });
    }

    @AfterEach
    void nothingBroke() {
        page.screenshot(new Page.ScreenshotOptions().setPath(ConsoleBrowserTest.SCREENSHOTS.resolve("customer-" + test + ".png")).setFullPage(true));
        context.close();
        assertThat(problems).isEmpty();
    }

    @Test
    void somebodyNewSignsUpAndPaysAFriend() {
        signUp("Bongani", email);
        logIn(email);
        String his = page.locator("#number").textContent();
        button("Log out").click();
        assertThat(page.locator("#notice")).hasText("You are signed out.");

        String hers = "thandi." + email;
        signUp("Thandi", hers);
        logIn(hers);
        assertThat(page.locator("h1:visible")).hasText("Hello, Thandi.");
        assertThat(page.locator("#balance")).hasText("R1,000.00");
        page.locator("#bank").selectOption("SETTLE");
        page.locator("#to").fill(his);
        page.locator("#amount").fill("R 1,000.50");
        send("R1,000.50");
        assertThat(page.locator("#notice")).hasText("Not sent: you do not have enough.");
        page.locator("#amount").fill("250,5");
        page.locator("#note").fill("Lunch");
        send("R250.50");
        assertThat(page.locator("#notice")).hasText("R250.50 has arrived.");
        assertThat(page.locator("#balance")).hasText("R749.50");
        assertThat(page.locator("#payments li")).hasCount(3);
        assertThat(page.locator("#payments li").first()).containsText("To " + his);
        assertThat(page.locator("#payments li").first()).containsText("Arrived");
        assertThat(page.locator("#payments li").first()).containsText("Lunch");
    }

    @Test
    void everythingAboutAPaymentCanBeFoundAgain() {
        signUp("Thandi", email);
        page.locator("#go").click();
        assertThat(page.locator("#balance")).hasText("R1,000.00");
        assertThat(page.locator("#on-its-way")).hasText("Nothing is on its way.");
        pay("B-100", "100", "Rent");
        send("R100.00");
        assertThat(page.locator("#on-its-way")).hasText("R100.00 more is on its way to somebody.");
        pay("B-200", "5000", "");
        send("R5,000.00");
        assertThat(page.locator("#payments li")).hasCount(3);

        page.locator("#show").selectOption("FAILED");
        assertThat(page.locator("#payments li")).hasCount(1);
        assertThat(page.locator("#payments li")).containsText("you do not have enough");
        page.locator("#show").selectOption("ALL");
        page.locator("#search").fill("rent");
        assertThat(page.locator("#payments li")).hasCount(1);
        page.locator("#search").fill("nothing like this");
        assertThat(page.locator("#nothing")).hasText("No payment fits. Show everything, or look for something else.");
        page.locator("#search").fill("rent");

        button("To B-100 at Simulated Bank A").click();
        assertThat(page.locator("#sum")).hasText("−R100.00");
        assertThat(page.locator("#facts")).containsText("Rent");
        assertThat(page.locator("#steps")).containsText("Settle took the money from your account");
        assertThat(page.locator("#entries")).containsText("Your account");
        page.keyboard().press("Escape");
        assertThat(page.locator("#details")).isHidden();

        page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Statement")).click();
        assertThat(page.locator("#movements tr")).hasCount(2);
        assertThat(page.locator("#movements tr").first()).containsText("Payment taken: To B-100 at Simulated Bank A");
        assertThat(page.locator("#movements tr").first()).containsText("R900.00");
        page.locator("#until").fill("2020-01-01");
        assertThat(page.locator("#no-movements")).isVisible();
        page.locator("#from").fill("2021-01-01");
        assertThat(page.locator("#period-notice")).hasText("The first day must not be after the last.");
    }

    @Test
    void aPaymentIsReadBeforeItIsSent() {
        signUp("Thandi", email);
        page.locator("#go").click();
        assertThat(page.locator("#balance")).hasText("R1,000.00");
        button("Check the payment").click();
        says("Enter the account number to pay to.", "#to");
        page.locator("#to").fill("b-100");
        page.locator("#amount").fill("-5");
        button("Check the payment").click();
        says("Enter an amount, such as 50 or 49.90.", "#amount");
        pay("b-100", "7.5", "");
        assertThat(page.locator("#check-title")).isFocused();
        assertThat(page.locator("#check-list")).containsText("B-100");
        assertThat(page.locator("#check-list")).containsText("Simulated Bank A");
        assertThat(page.locator("#check-list")).containsText("R7.50");
        button("Change something").click();
        assertThat(page.locator("#to")).isFocused();
        assertThat(page.locator("#payments li")).hasCount(1);
        pay("CUST-NOBODY", "7.5", "");
        button("Change something").click();
        page.locator("#bank").selectOption("SETTLE");
        button("Check the payment").click();
        button("Send R7.50").click();
        says("Nobody at Settle has the account number CUST-NOBODY.", "#to");
        assertThat(page.locator("#balance")).hasText("R1,000.00");
    }

    @Test
    void aNewPasswordWorksFromThenOn() {
        signUp("Thandi", email);
        page.locator("#go").click();
        page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Profile")).click();
        assertThat(page.locator("#me")).containsText(email);
        page.locator("#old-password").fill("something else");
        page.locator("#new-password").fill("a longer sentence than before");
        button("Change password").click();
        assertThat(page.locator("#password-notice")).hasText("That is not your password.");
        page.locator("#old-password").fill(PASSWORD);
        button("Change password").click();
        assertThat(page.locator("#password-notice")).hasText("Your password is changed.");
        button("Log out").click();
        page.locator("#username").fill(email);
        page.locator("#password").fill("a longer sentence than before");
        button("Log in").click();
        assertThat(page).hasURL(url + "/account/index.html");
    }

    /** The email is known, with another password. The page does not say so, and does not claim a login either. */
    @Test
    void whoSignedUpBeforeIsAskedToLogIn() {
        signUp("Thandi", email);
        context.clearCookies();
        page.navigate(url + "/home/sign-up.html");
        fill("Thandi", email, "another long password");
        button("Create account").click();
        assertThat(page.locator("#go")).hasText("Log in");
        assertThat(page.locator("#go")).hasAttribute("href", "/console/login.html");
        assertThat(page.locator("#before")).isVisible();
    }

    @Test
    void wrongAddressesGetAPage() {
        page.navigate(url + "/console/login.html");
        page.locator("#username").fill("operator");
        page.locator("#password").fill("correct horse battery");
        button("Log in").click();
        assertThat(page).hasURL(url + "/console/overview.html");
        assertThat(page.navigate(url + "/console/nowhere.html").status()).isEqualTo(404);
        assertThat(page.locator("h1")).hasText("There is no such page.");
        signUp("Thandi", email);
        assertThat(page.navigate(url + "/actuator/metrics").status()).isEqualTo(403);
        assertThat(page.locator("h1")).hasText("This page is not for you.");
    }

    @Test
    void everybodyCanReadWhatTheApiDoes() {
        page.navigate(url + "/swagger-ui.html");
        assertThat(page).hasTitle("API · Settle");
        assertThat(page.locator(".settle-header .brand")).hasText("Settle");
        assertThat(page.locator(".opblock-tag").first()).containsText("Payments");
        assertThat(page.locator(".swagger-ui .topbar")).isHidden();
    }

    @Test
    void thePlantBloomsOnlyWhenSettleHasOpenedTheAccount() {
        page.navigate(url + "/home/sign-up.html");
        page.evaluate("document.fonts.ready.then(() => null)");
        String bud = flower();
        fill("Thandi", email, PASSWORD);
        String grown = flower();
        assertThat(grown).isNotEqualTo(bud);
        assertThat(page.locator("#who")).hasText("Thandi");

        page.route("**/sign-up", Route::abort);
        button("Create account").click();
        assertThat(page.locator("#notice")).containsText("No answer from Settle. Check your connection");
        assertThat(flower()).as("not yet").isEqualTo(grown);
        assertThat(page.locator("#pill")).hasText("Not open yet");
        page.unroute("**/sign-up");

        button("Create account").click();
        assertThat(page.locator("h1:visible")).hasText("It’s blooming, Thandi.");
        assertThat(page.locator("h1:visible")).isFocused();
        assertThat(page.locator("#pill")).hasText("Open");
        assertThat(flower()).isNotEqualTo(grown);
        assertThat(page.locator("#go")).hasText("Go to my account");
        page.locator("#go").click();
        assertThat(page.locator("h1:visible")).hasText("Hello, Thandi.");
    }

    @Test
    void theFormSaysWhatIsWrong() {
        page.navigate(url + "/home/sign-up.html");
        button("Create account").click();
        says("Enter your first name.", "#firstName");
        fill("Thandi", "thandi", "");
        button("Create account").click();
        says("Enter an email address, such as name@example.com.", "#email");
        fill("Thandi", email, "too short");
        button("Create account").click();
        says("That password has 9 characters. Use at least 12.", "#password");
        fill("Thandi", email, email);
        button("Create account").click();
        says("Your password must not be your email address.", "#password");

        page.route("**/sign-up", route -> route.fulfill(new Route.FulfillOptions().setStatus(429).setHeaders(Map.of("Retry-After", "1500"))));
        page.locator("#password").fill(PASSWORD);
        button("Create account").click();
        assertThat(page.locator("#notice")).hasText("Too many sign-ups for now. Try again in 25 minutes.");
    }

    @Test
    void aPaymentWithoutAnAnswerIsMadeOnceWhenItIsSentAgain() {
        signUp("Thandi", email);
        logIn(email);
        AtomicInteger sent = new AtomicInteger();
        // The first one arrives, but its answer is lost on the way back.
        page.route("**/me/payments", route -> {
            if (route.request().method().equals("POST") && sent.incrementAndGet() == 1) {
                route.fetch();
                route.abort();
            } else {
                route.resume();
            }
        });
        page.locator("#to").fill("B-100");
        page.locator("#amount").fill("100");
        send("R100.00");
        assertThat(page.locator("#check-notice")).containsText("it will be paid once, never twice");
        assertThat(button("Change something")).isHidden();
        button("Send R100.00").click();
        assertThat(page.locator("#notice")).hasText("R100.00 has left your account. Follow it below.");
        assertThat(sent).hasValue(2);
        assertThat(page.locator("#balance")).hasText("R900.00");
        assertThat(page.locator("#payments li")).hasCount(2);
        assertThat(page.locator("#payments li").first()).containsText("To B-100 at Simulated Bank A");
    }

    @Test
    void aPhoneAndAKeyboardAreEnoughForAllOfIt() {
        open(new Browser.NewContextOptions().setViewportSize(360, 740).setReducedMotion(ReducedMotion.REDUCE));
        page.navigate(url + "/home/sign-up.html");
        fitsThePhone();
        page.keyboard().press("Tab"); // the brand
        for (String entry : List.of("Thandi", email)) {
            page.keyboard().press("Tab");
            page.keyboard().type(entry);
        }
        page.keyboard().press("Tab"); // Show
        assertThat(outline()).isEqualTo("solid");
        page.keyboard().press("Tab");
        page.keyboard().type(PASSWORD);
        page.keyboard().press("Enter");
        assertThat(page.locator("h1:visible")).hasText("It’s blooming, Thandi.");
        page.keyboard().press("Tab");
        page.keyboard().press("Enter");
        assertThat(page).hasURL(url + "/account/index.html");
        assertThat(page.locator("#balance")).hasText("R1,000.00");
        fitsThePhone();

        page.locator("#to").focus();
        page.keyboard().type("B-200");
        page.keyboard().press("Tab");
        assertThat(outline()).isEqualTo("solid");
        page.keyboard().type("5");
        page.keyboard().press("Enter");
        assertThat(page.locator("#check-title")).isFocused();
        fitsThePhone();
        page.keyboard().press("Tab");
        page.keyboard().press("Enter");
        assertThat(page.locator("#notice")).containsText("R5.00 has left your account.");
        button("To B-200 at Simulated Bank A").click();
        assertThat(page.locator("#sum")).hasText("−R5.00");
        fitsThePhone();
        button("Close").click();
        for (String part : List.of("Statement", "Profile")) {
            page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName(part)).click();
            assertThat(page.locator("h1:visible")).hasText(part);
            fitsThePhone();
        }
    }

    @Test
    void whoDeletesTheirAccountIsToldAndCannotLogInAgain() {
        signUp("Thandi", email);
        logIn(email);
        page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Profile")).click();
        page.getByText("Delete my account").first().click();
        page.locator("#password").fill("something else");
        page.locator("#remove").click();
        assertThat(page.locator("#delete-notice")).hasText("That is not your password.");
        page.locator("#password").fill(PASSWORD);
        page.locator("#remove").click();
        assertThat(page.locator("#notice")).hasText("Your account is deleted. Settle has forgotten your name and email.");

        page.locator("#username").fill(email);
        page.locator("#password").fill(PASSWORD);
        button("Log in").click();
        assertThat(page.locator("#notice")).hasText("That name and password did not match.");
        page.navigate(url + "/account/index.html");
        assertThat(page).hasURL(url + "/console/login.html");
    }

    @Test
    void withoutALoginThePagesSaySo() {
        page.route("**/login/options", route -> route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                .setBody("{\"guest\":false,\"login\":false,\"signUp\":false}")));
        page.navigate(url + "/console/login.html");
        assertThat(page.locator("h1:visible")).hasText("No login needed here.");
        assertThat(page.locator("#login")).isHidden();
        page.navigate(url + "/home/sign-up.html");
        assertThat(page.locator("h1:visible")).hasText("Sign-up is not open here.");
        assertThat(page.locator("#why")).containsText("compose.login.yaml");
    }

    private void signUp(String name, String address) {
        page.navigate(url + "/home/sign-up.html");
        fill(name, address, PASSWORD);
        button("Create account").click();
        assertThat(page.locator("h1:visible")).hasText("It’s blooming, " + name + ".");
    }

    private void logIn(String address) {
        page.navigate(url + "/console/login.html");
        page.locator("#username").fill(address);
        page.locator("#password").fill(PASSWORD);
        button("Log in").click();
        assertThat(page).hasURL(url + "/account/index.html");
        assertThat(page.locator("#balance")).containsText("R");
    }

    private void pay(String number, String amount, String note) {
        page.locator("#to").fill(number);
        page.locator("#amount").fill(amount);
        page.locator("#note").fill(note);
        button("Check the payment").click();
    }

    /** Checks what is in the form, if that has not happened yet, and sends it. */
    private void send(String amount) {
        if (page.locator("#check").isHidden()) {
            button("Check the payment").click();
        }
        button("Send " + amount).click();
    }

    private void fill(String name, String address, String password) {
        page.locator("#firstName").fill(name);
        page.locator("#email").fill(address);
        page.locator("#password").fill(password);
    }

    private void says(String text, String field) {
        assertThat(page.locator("#notice")).hasText(text);
        assertThat(page.locator(field)).isFocused();
    }

    private void fitsThePhone() {
        assertThat((int) page.evaluate("document.documentElement.scrollWidth")).as("nothing is cut off at " + page.url()).isEqualTo(360);
    }

    private String outline() {
        return (String) page.evaluate("getComputedStyle(document.activeElement).outlineStyle");
    }

    private String flower() {
        return (String) page.evaluate("document.getElementById('flower').toDataURL()");
    }

    private Locator button(String name) {
        return page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(name).setExact(true));
    }
}
