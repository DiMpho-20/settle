package dev.settle.core.api;

import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.oas.models.tags.Tag;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * What the generated API description cannot know from the controllers: what each request is for, which
 * answers it can get besides the good one, and what an error looks like. A test fails for a request
 * that is missing here.
 */
@Configuration
class ApiDescription {

    /** In the order in which the documentation shows them. */
    private static final Map<String, String> GROUPS = new LinkedHashMap<>();

    static {
        GROUPS.put("Payments", "Make payments and follow them.");
        GROUPS.put("Accounts", "Customers' accounts, their statements, and synthetic money for them.");
        GROUPS.put("Operations", "What needs a person: unresolved payments, dead letters, contradictions, and the invariants.");
        GROUPS.put("Settlement", "Settlement cycles, the central bank's confirmations and the banks' statements.");
        GROUPS.put("Incoming payments", "Payments that other banks sent to customers here.");
        GROUPS.put("Customer's own account", "For people who signed up. Everything is about the customer who is signed in.");
        GROUPS.put("Simulation", "Makes simulated banks and the central bank fail.");
        GROUPS.put("Signing in", "For the pages. Programs send the operator's login with each request instead.");
        GROUPS.put("Banks", "What the simulated banks call. They identify themselves with the Settle-Participant-Token header.");
    }

    /** @param answers the good answers, then the errors */
    private record Described(String group, String summary, List<Integer> answers) {}

    private static final Map<String, Described> REQUESTS = new LinkedHashMap<>();

    private static void describe(String request, String group, String summary, Integer... answers) {
        REQUESTS.put(request, new Described(group, summary, List.of(answers)));
    }

    static {
        describe("POST /payments", "Payments", "Make a payment, at most once per Idempotency-Key. 201 if its outcome is final, 202 while another bank is involved",
                201, 202, 400, 409, 422, 503);
        describe("GET /payments", "Payments", "List payments page by page", 200, 400);
        describe("GET /payments/{id}", "Payments", "Read one payment", 200, 404);
        describe("GET /ops/payments/{id}/history", "Payments", "Read everything that happened to a payment, with its ledger entries", 200, 404);

        describe("GET /accounts", "Accounts", "List customers' accounts page by page, or look for one by number or name", 200, 400);
        describe("GET /accounts/{id}", "Accounts", "Read one account and its balance", 200, 404);
        describe("GET /accounts/{id}/statement", "Accounts", "Read what moved on an account, with the balance after each movement", 200, 400, 404);
        describe("POST /sim/accounts", "Accounts", "Open an account for a simulated customer", 201, 400, 409, 422);
        describe("POST /sim/accounts/{id}/deposits", "Accounts", "Put synthetic money on a customer's account, at most once per Idempotency-Key", 204, 400, 404, 409, 422);
        describe("GET /ops/ledger-entries/{id}", "Accounts", "Read a ledger entry with its debits and credits", 200, 404);

        describe("GET /ops/overview", "Operations", "Settle in numbers: the last 24 hours, what waits, and the next settlement", 200);
        describe("GET /ops/banks", "Operations", "List the banks with whether they answer and what went on with them in the last 24 hours", 200);
        describe("GET /ops/banks/{code}/messages", "Operations", "List the latest messages between Settle and a bank", 200, 404);
        describe("GET /ops/desk", "Operations", "Everything the operator desk shows", 200);
        describe("GET /ops/unresolved-payments", "Operations", "List payments without an outcome that are older than a number of seconds", 200, 400);
        describe("POST /ops/payments/{id}/resolution", "Operations", "Decide the outcome of a payment by evidence from outside Settle", 200, 400, 404, 409, 422);
        describe("GET /ops/payments/{id}/actions", "Operations", "List what operators did with a payment", 200, 404);
        describe("GET /ops/dead-letters", "Operations", "List instructions that Settle gave up sending", 200);
        describe("POST /ops/dead-letters/{eventId}/retry", "Operations", "Send such an instruction again", 200, 400, 404, 409, 422);
        describe("GET /ops/conflicting-reports", "Operations", "List reports of banks that contradict an outcome", 200);
        describe("POST /ops/conflicting-reports/{messageId}/review", "Operations", "Record what a person found out about such a report", 200, 400, 404, 409, 422);
        describe("GET /ops/invariants", "Operations", "Check every invariant of the whole database", 200, 503);

        describe("GET /ops/settlement-cycles", "Settlement", "List the latest settlement cycles with positions, confirmations and statements", 200);
        describe("GET /ops/settlement-cycles/{id}", "Settlement", "Read one settlement cycle", 200, 404);
        describe("GET /ops/reconciliation-exceptions", "Settlement", "List differences between a bank's statement and Settle's payments", 200, 400);
        describe("POST /ops/reconciliation-exceptions/{id}/resolution", "Settlement", "Close a difference with an explanation. It moves no money", 200, 400, 404, 409, 422);
        describe("GET /ops/refused-statements", "Settlement", "List statements that Settle could not use", 200);

        describe("GET /ops/incoming-payments", "Incoming payments", "List the latest incoming payments, or find them by reference", 200);
        describe("GET /ops/incoming-payments/{id}", "Incoming payments", "Read an incoming payment with what happened to it", 200, 404);
        describe("POST /ops/incoming-payments/{id}/return", "Incoming payments", "Send the whole amount back to where it came from, at most once", 201, 202, 400, 404, 409, 422, 503);

        describe("POST /sign-up", "Customer's own account", "Open an account for oneself", 204, 400, 404, 409, 422);
        describe("GET /me", "Customer's own account", "Read the own name, email, account and balance", 200);
        describe("GET /me/payments", "Customer's own account", "List what came in and went out page by page, or look for an account number or a note", 200, 400);
        describe("GET /me/payments/{id}", "Customer's own account", "Read one of the own payments, with what happened to it and its ledger entries", 200, 404);
        describe("GET /me/statement", "Customer's own account", "Read what moved on the own account, with the balance after each movement", 200, 400);
        describe("POST /me/payments", "Customer's own account", "Pay somebody, at most once per Idempotency-Key", 201, 202, 400, 409, 422, 503);
        describe("POST /me/password", "Customer's own account", "Choose a new password, which signs the customer out everywhere else", 204, 400, 422);
        describe("POST /me/deletion", "Customer's own account", "Delete the own name, email, notes and password and close the account", 204, 400, 409, 422);

        describe("GET /sim/banks", "Simulation", "List the simulated banks", 200);
        describe("PUT /sim/banks/{code}/scenario", "Simulation", "Choose how a simulated bank fails from now on", 204, 400, 404, 409, 503);
        describe("GET /sim/banks/{code}/accounts/{account}", "Simulation", "Read an account in a simulated bank's own books", 200, 404, 503);
        describe("POST /sim/banks/{code}/payments", "Simulation", "Have a simulated bank pay a customer of Settle", 202, 400, 404, 422, 503);
        describe("GET /sim/banks/{code}/payments/{messageId}", "Simulation", "Read what became of such a payment at the bank", 200, 404, 503);
        describe("GET /sim/lab", "Simulation", "List the failures that the failure lab can show with a bank", 200, 400, 404, 503);
        describe("POST /sim/lab/runs", "Simulation", "Make a payment that fails in a chosen way", 202, 400, 404, 409, 422, 503);
        describe("GET /sim/lab/runs/{paymentId}/books", "Simulation", "Compare both sides' books for that payment and check its invariants", 200, 404, 503);
        describe("GET /sim/central-bank", "Simulation", "Read how the central bank behaves and what it has moved", 200);
        describe("PUT /sim/central-bank/behaviour", "Simulation", "Choose how the central bank fails for the next requests", 200, 400);

        describe("POST /participants/{code}/status-reports", "Banks", "Report what became of a payment", 200, 400, 401, 404, 409, 413);
        describe("POST /participants/{code}/instructions", "Banks", "Pay a customer of Settle", 200, 400, 401, 404, 409, 413, 503);
        describe("GET /participants/{code}/instructions/{messageId}", "Banks", "Ask what became of such a payment", 200, 401, 404);

        describe("GET /session", "Signing in", "Read who is signed in", 200);
        describe("GET /login/options", "Signing in", "Read whether guests are let in and people can sign up", 200);
        describe("POST /login/guest", "Signing in", "Start a guest session", 204, 403, 404);
    }

    private static final Map<Integer, String> MEANINGS = Map.ofEntries(
            Map.entry(200, "Done"), Map.entry(201, "Created, and final"), Map.entry(202, "Accepted, and not final yet"), Map.entry(204, "Done"),
            Map.entry(400, "The request cannot be read or lacks something"), Map.entry(401, "No valid login or token"),
            Map.entry(403, "The login may not do this"), Map.entry(404, "There is no such thing"),
            Map.entry(409, "It contradicts what has already happened, or the same request is still running"),
            Map.entry(413, "The request is too large"), Map.entry(422, "It was understood and cannot be done"),
            Map.entry(429, "Too many requests from this address; Retry-After says when to go on"),
            Map.entry(503, "Settle or the bank cannot do it just now; sending the same request again is safe"));

    static Set<String> described() {
        return REQUESTS.keySet();
    }

    @Bean
    OpenAPI settleApi() {
        return new OpenAPI().info(new Info().title("Settle").version("0.1").description("""
                A simulated payment ledger and switch. No real banks and no real money.

                **Amounts** are strings in major units with a point, such as `"12.50"`, so that no client reads them as binary fractions.

                **Repeating a request.** Requests that move money need an `Idempotency-Key` header. The same key with the same body gets the \
                first answer again, marked `Idempotent-Replayed: true`. The same key with another body is refused.

                **Errors** are problem details (RFC 9457). `type` names the kind of error and `detail` says what to change.

                **Limits.** One address may send a limited number of requests per minute. Above that the answer is 429."""))
                .tags(GROUPS.entrySet().stream().map(group -> new Tag().name(group.getKey()).description(group.getValue())).toList())
                .servers(List.of(new Server().url("/").description("This copy of Settle")))
                .schemaRequirement("login", new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("basic"))
                .addSecurityItem(new SecurityRequirement().addList("login"));
    }

    @Bean
    OpenApiCustomizer describeRequests() {
        return api -> {
            api.getPaths().remove("/"); // the homepage
            ModelConverters.getInstance().read(PaymentResponse.class).forEach(api.getComponents()::addSchemas);
            api.getComponents().addSchemas("Problem", new ObjectSchema().description("An error")
                    .addProperty("type", new StringSchema().example("https://settle.dev/problems/invalid-payment"))
                    .addProperty("title", new StringSchema()).addProperty("status", new IntegerSchema())
                    .addProperty("detail", new StringSchema().description("What was wrong, for a person"))
                    .addProperty("instance", new StringSchema()));
            api.getPaths().forEach((path, item) -> item.readOperationsMap().forEach((method, operation) -> {
                Described described = REQUESTS.get(method + " " + path);
                if (described != null) {
                    describe(operation, described, path.startsWith("/participants/"));
                }
            }));
        };
    }

    private static void describe(Operation operation, Described described, boolean fromABank) {
        operation.summary(described.summary()).tags(List.of(described.group()));
        if (operation.getParameters() != null) {
            operation.getParameters().stream().filter(parameter -> "Idempotency-Key".equals(parameter.getName()))
                    .forEach(parameter -> parameter.required(true).description("Chosen by the caller, up to 255 characters, the same for every repetition of this request"));
        }
        Content result = operation.getResponses().values().stream().map(ApiResponse::getContent).filter(content -> content != null).findFirst().orElse(null);
        if (described.summary().startsWith("Make a payment, at most once")) { // it is stored and sent as text
            result = json(new Schema<>().$ref("#/components/schemas/PaymentResponse"), "application/json");
        }
        ApiResponses responses = new ApiResponses();
        int[] always = fromABank ? new int[0] : new int[] {401, 403, 429};
        for (int status : IntStream.concat(described.answers().stream().mapToInt(Integer::intValue), Arrays.stream(always)).sorted().distinct().toArray()) {
            ApiResponse response = new ApiResponse().description(MEANINGS.get(status));
            if (status >= 400) {
                response.content(json(new Schema<>().$ref("#/components/schemas/Problem"), "application/problem+json"));
            } else if (status < 204) {
                response.content(result);
            }
            responses.addApiResponse(Integer.toString(status), response);
        }
        operation.responses(responses);
        if (fromABank) {
            operation.security(List.of());
        }
    }

    private static Content json(Schema<?> schema, String type) {
        return new Content().addMediaType(type, new MediaType().schema(schema));
    }
}
