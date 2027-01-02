package dev.settle.core.api;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springdoc.core.properties.SwaggerUiConfigProperties;
import org.springdoc.core.properties.SwaggerUiOAuthProperties;
import org.springdoc.core.providers.ObjectMapperProvider;
import org.springdoc.webmvc.ui.SwaggerIndexPageTransformer;
import org.springdoc.webmvc.ui.SwaggerWelcomeCommon;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.resource.ResourceTransformerChain;
import org.springframework.web.servlet.resource.TransformedResource;

/** Makes the page of Swagger UI one of Settle's: its name, its colours, and a way back. */
@Component
class ApiPage extends SwaggerIndexPageTransformer {

    private static final String HEADER = """
            <body>
                <header class="settle-header">
                  <a class="brand" href="/">Settle</a>
                  <nav aria-label="Settle">
                    <a href="https://settle-docs.netlify.app/api/reference/">Guide with examples</a>
                    <a href="/v3/api-docs">OpenAPI as JSON</a>
                    <a href="/console/login.html">Log in</a>
                  </nav>
                </header>""";

    ApiPage(SwaggerUiConfigProperties config, SwaggerUiOAuthProperties login, SwaggerWelcomeCommon welcome, ObjectMapperProvider mapper) {
        super(config, login, welcome, mapper);
    }

    @Override
    public Resource transform(HttpServletRequest request, Resource resource, ResourceTransformerChain chain) throws IOException {
        Resource page = super.transform(request, resource, chain);
        if (!"index.html".equals(resource.getFilename())) {
            return page;
        }
        String html = page.getContentAsString(StandardCharsets.UTF_8)
                .replace("<title>Swagger UI</title>", "<title>API · Settle</title>\n    <meta name=\"viewport\" content=\"width=device-width\">")
                .replaceAll("\\s*<link rel=\"icon\"[^>]*>", "")
                .replace("</head>", "  <link rel=\"icon\" href=\"data:,\" />\n    <link rel=\"stylesheet\" href=\"/home/api.css\" />\n  </head>")
                .replace("<body>", HEADER);
        return new TransformedResource(page, html.getBytes(StandardCharsets.UTF_8));
    }
}
