package dev.settle.core.paymentswitch;

import java.net.URI;

public record Participant(String code, String name, URI baseUrl) {}
