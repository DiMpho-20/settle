package dev.settle.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The user stories say "Pass" with a link to a test. A test that was renamed or removed must not leave a promise behind. */
class UserStoriesTest {

    private static final Path REPOSITORY = Path.of("..");
    private static final Pattern PASS = Pattern.compile("\\[Pass]\\(https://github\\.com/DiMpho-20/settle/blob/main/(\\S+) '\\w+\\.(\\w+)'\\)");

    @Test
    void everyPassNamesATestThatExists() throws IOException {
        String stories = Files.readString(REPOSITORY.resolve("docs/project/user-stories.md"));
        List<MatchResult> passes = PASS.matcher(stories).results().toList();
        assertThat(passes).hasSizeGreaterThan(50);
        assertThat(stories.split("\\[Pass]", -1)).as("links that are written as expected").hasSize(passes.size() + 1);
        for (MatchResult pass : passes) {
            Path file = REPOSITORY.resolve(pass.group(1));
            assertThat(file).exists();
            assertThat(Files.readString(file)).as(pass.group(1)).contains("void " + pass.group(2) + "(");
        }
    }
}
