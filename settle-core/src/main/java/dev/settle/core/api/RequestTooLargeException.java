package dev.settle.core.api;

import java.io.IOException;

/** The request body is larger than Settle reads (413). An IOException, because reading the body is what fails. */
class RequestTooLargeException extends IOException {

    RequestTooLargeException(long limit) {
        super("the request body may be at most " + limit + " bytes");
    }
}
