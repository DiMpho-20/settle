package dev.settle.core.customers;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** A sign-up form that can be used. Its text says nothing about the person, so that it cannot end up in a log. */
public record SignUp(String firstName, String email, String password) {

    static final int MIN_PASSWORD_LENGTH = 12;
    /** bcrypt looks at no more than this. */
    static final int MAX_PASSWORD_BYTES = 72;

    private static final Pattern EMAIL = Pattern.compile("^[^\\s@\\p{Cntrl}]+@[^\\s@\\p{Cntrl}]+\\.[^\\s@\\p{Cntrl}]+$");

    public SignUp {
        firstName = firstName == null ? "" : firstName.strip();
        email = email == null ? "" : email.strip();
        password = password == null ? "" : password;
        if (firstName.isEmpty()) {
            throw new InvalidSignUpException("firstName", "Enter your first name.");
        }
        if (firstName.length() > 24 || firstName.codePoints().anyMatch(Character::isISOControl)) {
            throw new InvalidSignUpException("firstName", "Use at most 24 letters for your first name.");
        }
        if (!isEmail(email)) {
            throw new InvalidSignUpException("email", "Enter an email address, such as name@example.com.");
        }
        checkPassword(password, email);
    }

    /** The same rules for the first password and for every later one. */
    static void checkPassword(String password, String email) {
        if (password.codePointCount(0, password.length()) < MIN_PASSWORD_LENGTH) {
            throw new InvalidSignUpException("password", "Use at least " + MIN_PASSWORD_LENGTH + " characters for your password.");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new InvalidSignUpException("password", "Use at most " + MAX_PASSWORD_BYTES + " characters for your password.");
        }
        if (password.equalsIgnoreCase(email)) {
            throw new InvalidSignUpException("password", "Your password must not be your email address.");
        }
    }

    /** Whether it has the shape of an address. Whether it exists, only an email could show. */
    static boolean isEmail(String text) {
        return text.length() <= 254 && EMAIL.matcher(text).matches();
    }

    @Override
    public String toString() {
        return "SignUp";
    }
}
