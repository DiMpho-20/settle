package dev.settle.core.api;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Shows the homepage at the root URL. Everyone may open it; the console behind it asks for a login. */
@RestController
class HomeController {

    private static final Resource HOMEPAGE = new ClassPathResource("static/home/index.html");

    @GetMapping("/")
    ResponseEntity<Resource> home() {
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(HOMEPAGE);
    }
}
