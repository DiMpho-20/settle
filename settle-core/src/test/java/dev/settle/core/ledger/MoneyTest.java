package dev.settle.core.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Currency;
import org.junit.jupiter.api.Test;

class MoneyTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    static final Currency USD = Currency.getInstance("USD");
    static final Currency JPY = Currency.getInstance("JPY");

    @Test
    void parsesMajorUnitsExactly() {
        assertThat(Money.parse("12.34", ZAR).minorUnits()).isEqualTo(1234);
        assertThat(Money.parse("0.10", ZAR).minorUnits()).isEqualTo(10);
        assertThat(Money.parse("500", JPY).minorUnits()).isEqualTo(500);
    }

    @Test
    void rejectsMorePrecisionThanTheCurrencyAllows() {
        assertThatThrownBy(() -> Money.parse("10.005", ZAR)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.parse("1.5", JPY)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cannotBeBuiltFromFloatingPoint() {
        boolean acceptsFloatingPoint = Arrays.stream(Money.class.getDeclaredMethods())
                .filter(m -> java.lang.reflect.Modifier.isStatic(m.getModifiers()))
                .map(Method::getParameterTypes)
                .flatMap(Arrays::stream)
                .anyMatch(t -> t == double.class || t == float.class || t == Double.class || t == Float.class);
        assertThat(acceptsFloatingPoint).isFalse();
    }

    @Test
    void arithmeticStaysInOneCurrency() {
        assertThat(Money.of(100, ZAR).plus(Money.of(50, ZAR))).isEqualTo(Money.of(150, ZAR));
        assertThat(Money.of(100, ZAR).minus(Money.of(150, ZAR))).isEqualTo(Money.of(-50, ZAR));
        assertThatThrownBy(() -> Money.of(100, ZAR).plus(Money.of(1, USD)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void arithmeticOverflowFailsInsteadOfWrapping() {
        assertThatThrownBy(() -> Money.of(Long.MAX_VALUE, ZAR).plus(Money.of(1, ZAR)))
                .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> Money.of(Long.MIN_VALUE, ZAR).negate()).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void formatsInMajorUnits() {
        assertThat(Money.of(123456, ZAR)).hasToString("ZAR 1234.56");
        assertThat(Money.of(-5, ZAR)).hasToString("ZAR -0.05");
    }
}
