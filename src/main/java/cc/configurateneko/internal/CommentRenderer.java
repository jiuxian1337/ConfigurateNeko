package cc.configurateneko.internal;

import org.spongepowered.configurate.CommentedConfigurationNode;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Attaches comments to nodes and writes them into YAML output, since the Configurate YAML loader does not emit node comments.
 */
public final class CommentRenderer {

    private record Entry(int indent, String key) {}

    private CommentRenderer() {}

    /**
     * Sets each {@code @Setting} node's comment from the property keyed by its dotted path (e.g. {@code clear-block.interval}).
     */
    public static void inject(CommentedConfigurationNode node, Class<?> type, String prefix, Properties comments) {
        for (Field field : ConfigValidator.settings(type)) {
            String key = ConfigValidator.key(field);
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            CommentedConfigurationNode child = node.node(key);
            child.comment(comments.getProperty(path));
            if (ConfigValidator.isSection(field)) {
                inject(child, field.getType(), path, comments);
            }
        }
    }

    /**
     * Inserts {@code # comment} lines above each mapping key, skipping continuation lines of multi-line quoted scalars.
     */
    public static String render(String yaml, CommentedConfigurationNode root) {
        StringBuilder out = new StringBuilder();
        List<Entry> stack = new ArrayList<>();
        char quote = 0;
        for (String line : yaml.lines().toList()) {
            if (quote != 0) {
                quote = openQuote(line, quote);
            } else {
                String trimmed = line.strip();
                int colon = trimmed.indexOf(':');
                if (!trimmed.startsWith("#") && !trimmed.startsWith("-") && colon > 0
                        && (colon == trimmed.length() - 1 || trimmed.charAt(colon + 1) == ' ')) {
                    int indent = line.indexOf(trimmed);
                    while (!stack.isEmpty() && stack.get(stack.size() - 1).indent() >= indent) {
                        stack.remove(stack.size() - 1);
                    }
                    stack.add(new Entry(indent, unquote(trimmed.substring(0, colon))));
                    CommentedConfigurationNode node = root;
                    for (Entry entry : stack) {
                        node = node.node(entry.key());
                    }
                    if (node.comment() != null) {
                        for (String comment : node.comment().split("\n")) {
                            out.append(" ".repeat(indent)).append("# ").append(comment).append('\n');
                        }
                    }
                    quote = openQuote(trimmed.substring(colon + 1).strip(), (char) 0);
                }
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    /**
     * Returns the quote character still open at the end of {@code text}, or {@code 0} if none.
     */
    private static char openQuote(String text, char quote) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote == 0) {
                if (c != '\'' && c != '"') {
                    return 0;
                }
                quote = c;
            } else if (quote == '"' && c == '\\') {
                i++;
            } else if (c == quote) {
                if (quote == '\'' && i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                    i++;
                } else {
                    return 0;
                }
            }
        }
        return quote;
    }

    private static String unquote(String key) {
        return key.length() >= 2 && (key.charAt(0) == '\'' || key.charAt(0) == '"') && key.charAt(key.length() - 1) == key.charAt(0)
                ? key.substring(1, key.length() - 1)
                : key;
    }
}
