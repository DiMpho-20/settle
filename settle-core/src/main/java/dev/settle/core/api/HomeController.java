package dev.settle.core.api;

import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Sends a browser opening the root URL to the API documentation instead of an error page. */
@RestController
class HomeController {

    @GetMapping("/")
    ResponseEntity<Void> home() {
        return ResponseEntity.status(302).location(URI.create("/swagger-ui.html")).build();
    }
}
