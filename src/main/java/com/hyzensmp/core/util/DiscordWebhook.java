package com.hyzensmp.core.util;

import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Plain-text posts to one Discord webhook: rate-limited, mentions off, never on the calling thread. */
public final class DiscordWebhook {

    private static final Pattern ENV_REFERENCE = Pattern.compile("\\$\\{([A-Za-z0-9_]+)}");

    private final Plugin plugin;
    private final URI uri;
    private final String label;
    private final long minGapMillis;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private volatile long lastPost;
    private volatile long lastWarning;

    private DiscordWebhook(Plugin plugin, URI uri, String label, long minGapMillis) {
        this.plugin = plugin;
        this.uri = uri;
        this.label = label;
        this.minGapMillis = minGapMillis;
    }

    /** Null when {@code raw} is blank or an unset {@code ${VAR}}: every webhook is optional. */
    public static DiscordWebhook of(Plugin plugin, String raw, String configKey, String label, long minGapMillis) {
        String value = raw == null ? "" : raw.trim();
        Matcher matcher = ENV_REFERENCE.matcher(value);
        if (matcher.matches()) {
            value = System.getenv(matcher.group(1));
        }
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(value.trim());
            if (!"https".equals(uri.getScheme()) && !"http".equals(uri.getScheme())) {
                throw new IllegalArgumentException("not http(s)");
            }
            return new DiscordWebhook(plugin, uri, label, minGapMillis);
        } catch (IllegalArgumentException bad) {
            plugin.getLogger().warning(configKey + " is not a usable URL, so Discord posts are off.");
            return null;
        }
    }

    /** Post {@code text} as-is apart from Markdown escaping. Dropped, not queued, inside the minimum gap. */
    public void post(String text) {
        long now = System.currentTimeMillis();
        if (now - lastPost < minGapMillis) {
            return;
        }
        lastPost = now;
        // allowed_mentions empty: a player named like a role or @everyone pings nobody.
        String body = "{\"content\":" + json(escapeMarkdown(text)) + ",\"allowed_mentions\":{\"parse\":[]}}";
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        Schedulers.async(plugin, () -> send(request)
                .whenComplete((response, error) -> {
                    int status = response == null ? -1 : response.statusCode();
                    if (error == null && status >= 200 && status < 300) {
                        return;
                    }
                    long at = System.currentTimeMillis();
                    if (at - lastWarning > 60_000L) {
                        lastWarning = at;
                        plugin.getLogger().warning(label + " Discord post failed: "
                                + (error != null ? error.getMessage() : "HTTP " + status));
                    }
                }));
    }

    /** One retry on an I/O failure: a pooled keep-alive connection the far end already closed fails exactly once. */
    private CompletableFuture<HttpResponse<Void>> send(HttpRequest request) {
        return http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .handle((response, error) -> error == null ? CompletableFuture.completedFuture(response)
                        : error.getCause() instanceof IOException || error instanceof IOException
                        ? http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                        : CompletableFuture.<HttpResponse<Void>>failedFuture(error))
                .thenCompose(future -> future);
    }

    private static String escapeMarkdown(String text) {
        return text.replaceAll("([\\\\*_~`|>#\\[\\]()-])", "\\\\$1");
    }

    private static String json(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
