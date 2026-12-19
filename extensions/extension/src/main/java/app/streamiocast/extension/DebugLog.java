package app.streamiocast.extension;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.regex.Pattern;

/**
 * The patch's recent log lines, for the error dialog's "Copy details": an app may read its own
 * log. Links are cut to their host, as debrid links hold account tokens.
 */
final class DebugLog {
    private static final Pattern LINK = Pattern.compile("(https?://[^/\\s?#\"']+)[^\\s\"']*");

    private DebugLog() {
    }

    /** At most {@code maxLines} of the newest lines of this process with the patch's tag; off the main thread. */
    static String recent(int maxLines) {
        Deque<String> lines = new ArrayDeque<>();
        Process process = null;
        try {
            process = new ProcessBuilder("logcat", "-d", "-v", "time", "-t", "3000",
                    "--pid=" + android.os.Process.myPid()).redirectErrorStream(true).start();
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (!line.contains(CastHook.TAG)) continue;
                    lines.addLast(redact(line));
                    if (lines.size() > maxLines) lines.removeFirst();
                }
            }
        } catch (IOException | RuntimeException e) {
            return "(log not readable: " + e.getMessage() + ")";
        } finally {
            if (process != null) process.destroy();
        }
        return lines.isEmpty() ? "(no log lines)" : String.join("\n", lines);
    }

    /** Every link in the text cut to its host. */
    static String redact(String text) {
        return LINK.matcher(text).replaceAll("$1/…");
    }
}
