package dev.settle.core.api;

import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.exc.InputCoercionException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.deser.std.StdScalarDeserializer;
import tools.jackson.databind.exc.InvalidFormatException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.exc.ValueInstantiationException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/**
 * How request bodies are read: strictly, so that a mistake is refused rather than guessed at. Text
 * must be a JSON string without control characters, and a whole number must not have a fraction.
 *
 * <p>Requests from clients and operators may not contain unknown fields, because a misspelled
 * optional one would be lost without anyone noticing. Banks may add fields to their messages.
 */
@Component
class RequestJson implements WebMvcConfigurer {

    private final JsonMapper requests;
    private final JsonMapper bankMessages;

    RequestJson(JsonMapper json) {
        bankMessages = json.rebuild()
                .addModule(new SimpleModule("request text").addDeserializer(String.class, new Text()))
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .build();
        requests = bankMessages.rebuild().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    }

    @Override
    public void configureMessageConverters(HttpMessageConverters.ServerBuilder converters) {
        converters.withJsonConverter(new JacksonJsonHttpMessageConverter(requests));
    }

    /** Reads a message from a bank, or throws a {@link BadRequestException} that says what is wrong with it. */
    <T> T readBankMessage(String body, Class<T> type) {
        try {
            T message = bankMessages.readValue(body, type);
            if (message == null) {
                throw new BadRequestException("the message is empty");
            }
            return message;
        } catch (JacksonException e) {
            throw new BadRequestException(describe(e));
        }
    }

    /** What is wrong, in terms of the JSON. Jackson's own messages name classes and quote the input. */
    static String describe(JacksonException e) {
        String field = path(e);
        return switch (e) {
            case UnrecognizedPropertyException unknown -> "unknown field " + field;
            case InvalidFormatException invalid when invalid.getTargetType() != null && invalid.getTargetType().isEnum() ->
                    field + " must be one of " + String.join(", ", names(invalid.getTargetType()));
            case InvalidText text -> field + " " + text.getOriginalMessage();
            case ValueInstantiationException refused when refused.getCause() instanceof NullPointerException missing ->
                    missing.getMessage() + " is required"; // Objects.requireNonNull(value, "field")
            case ValueInstantiationException refused when refused.getCause() instanceof IllegalArgumentException invalid ->
                    invalid.getMessage();
            case InputCoercionException number -> field + " is out of range";
            case StreamReadException malformed -> "the body is not valid JSON";
            default -> field.isEmpty() ? "the body is not a JSON object of the expected form" : field + " has the wrong type";
        };
    }

    private static String path(JacksonException e) {
        StringBuilder path = new StringBuilder();
        for (JacksonException.Reference step : e.getPath()) {
            if (step.getPropertyName() != null) {
                path.append(path.isEmpty() ? "" : ".").append(step.getPropertyName());
            }
        }
        return path.toString();
    }

    private static String[] names(Class<?> type) {
        Object[] values = type.getEnumConstants();
        String[] names = new String[values.length];
        for (int i = 0; i < values.length; i++) {
            names[i] = ((Enum<?>) values[i]).name();
        }
        return names;
    }

    private static final class Text extends StdScalarDeserializer<String> {

        Text() {
            super(String.class);
        }

        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                throw new InvalidText(parser, "must be a string");
            }
            String text = parser.getString();
            // PostgreSQL cannot store NUL, and escape sequences would act on an operator's terminal.
            if (text.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')) {
                throw new InvalidText(parser, "must not contain control characters");
            }
            return text;
        }
    }

    private static final class InvalidText extends DatabindException {

        InvalidText(JsonParser parser, String message) {
            super(parser, message);
        }
    }
}
