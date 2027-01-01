package dev.settle.core.api;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * How long browsers keep the files of the pages. Answers of the API are not files and stay
 * {@code no-store}, which Spring Security sets for everything that does not say otherwise.
 *
 * <p>Pages, scripts and styles belong together, and their names do not change with their content. A
 * browser therefore keeps them but asks each time whether they are still the same, and gets a short
 * {@code 304}. Fonts and pictures never change under the same name, so it does not ask for a month.
 * Everything is {@code private}: no cache on the way may keep what is behind the login.
 */
@Configuration
class StaticFiles implements WebMvcConfigurer {

    private static final CacheControl ASK_EACH_TIME = CacheControl.noCache().cachePrivate();
    private static final CacheControl KEEP = CacheControl.maxAge(Duration.ofDays(30)).cachePrivate();

    private final Map<String, String> tags = new ConcurrentHashMap<>();

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        for (String folder : new String[] {"/console/", "/home/", "/account/"}) {
            String location = "classpath:/static" + folder;
            registry.addResourceHandler(folder + "*.woff2", folder + "*.png", folder + "*.webp", folder + "*.jpg", folder + "*.ico")
                    .addResourceLocations(location).setCacheControl(KEEP).setEtagGenerator(this::tag).setUseLastModified(false);
            registry.addResourceHandler(folder + "**")
                    .addResourceLocations(location).setCacheControl(ASK_EACH_TIME).setEtagGenerator(this::tag).setUseLastModified(false);
        }
    }

    /** From the content. The times of files in a jar say nothing about whether they changed. */
    private String tag(Resource file) {
        try {
            return tags.computeIfAbsent(file.getURL().toString() + file.lastModified(), key -> hash(file));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String hash(Resource file) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(file.getContentAsByteArray());
            return '"' + HexFormat.of().formatHex(hash, 0, 16) + '"';
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
