package cc.configurateneko.internal;

import cc.configurateneko.annotation.CommentKey;
import org.spongepowered.configurate.CommentedConfigurationNode;
import org.spongepowered.configurate.objectmapping.ConfigSerializable;
import org.spongepowered.configurate.objectmapping.meta.Setting;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Properties;

/**
 * Injects localized comments from {@link Properties} bundles into {@link CommentedConfigurationNode}
 * and renders them safely onto YAML output (compensating for SnakeYAML's omitted node comments).
 */
public final class CommentRenderer {

    private record MapEntry(int indent, String key) {}

    private CommentRenderer() {}

    public static void injectComments(CommentedConfigurationNode node, Class<?> type, String prefix, Properties comments) {
        if (comments.isEmpty()) {
            return;
        }
        for (Field field : ConfigValidator.allFields(type)) {
            Setting setting = field.getAnnotation(Setting.class);
            if (setting == null) {
                continue;
            }
            String settingKey = setting.value().isEmpty() ? field.getName() : setting.value();
            String fullPath = prefix.isEmpty() ? settingKey : prefix + "." + settingKey;
            CommentedConfigurationNode child = node.node(settingKey);

            CommentKey commentKey = field.getAnnotation(CommentKey.class);
            String propertyKey = commentKey != null ? commentKey.value() : fullPath;
            String text = comments.getProperty(propertyKey);
            if (text != null && !text.isEmpty()) {
                child.comment(text);
            }

            if (field.getType().isAnnotationPresent(ConfigSerializable.class)) {
                injectComments(child, field.getType(), fullPath, comments);
            }
        }
    }

    /**
     * Inserts {@code # ...} comment lines above matching keys in SnakeYAML block-style output,
     * safely skipping block scalars ({@code |} / {@code >}), multiline quoted strings, and list items.
     */
    public static String renderWithComments(String yaml, CommentedConfigurationNode root) {
        StringBuilder out = new StringBuilder(yaml.length() + 256);
        Deque<MapEntry> stack = new ArrayDeque<>();
        int blockScalarIndent = -1;
        char openQuote = 0;

        for (String line : yaml.split("\r?\n", -1)) {
            if (blockScalarIndent >= 0) {
                int indent = leadingSpaces(line);
                if (!line.trim().isEmpty() && indent <= blockScalarIndent) {
                    blockScalarIndent = -1;
                } else {
                    out.append(line).append('\n');
                    continue;
                }
            }

            if (openQuote != 0) {
                openQuote = updateQuoteState(line, openQuote);
                out.append(line).append('\n');
                continue;
            }

            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#") && !trimmed.startsWith("- ") && !"-".equals(trimmed)) {
                int colon = findKeyColon(trimmed);
                if (colon > 0) {
                    int indent = leadingSpaces(line);
                    String key = stripQuotes(trimmed.substring(0, colon).trim());
                    while (!stack.isEmpty() && stack.peek().indent() >= indent) {
                        stack.pop();
                    }
                    stack.push(new MapEntry(indent, key));

                    CommentedConfigurationNode node = resolvePath(root, stack);
                    if (!node.virtual() && node.comment() != null) {
                        String pad = line.substring(0, indent);
                        for (String commentLine : node.comment().split("\n")) {
                            out.append(pad).append("# ").append(commentLine).append('\n');
                        }
                    }

                    String afterColon = trimmed.substring(colon + 1).trim();
                    if (isBlockScalarIndicator(afterColon)) {
                        blockScalarIndent = indent;
                    } else if (!afterColon.isEmpty()) {
                        openQuote = updateQuoteState(afterColon, (char) 0);
                    }
                }
            }
            out.append(line).append('\n');
        }

        if (out.length() > 0 && out.charAt(out.length() - 1) == '\n') {
            out.setLength(out.length() - 1);
        }
        return out.toString();
    }

    private static CommentedConfigurationNode resolvePath(CommentedConfigurationNode root, Deque<MapEntry> stack) {
        List<MapEntry> ordered = new ArrayList<>(stack);
        Collections.reverse(ordered);
        CommentedConfigurationNode cur = root;
        for (MapEntry entry : ordered) {
            cur = cur.node(entry.key());
        }
        return cur;
    }

    private static int leadingSpaces(String line) {
        int indent = 0;
        while (indent < line.length() && line.charAt(indent) == ' ') {
            indent++;
        }
        return indent;
    }

    private static int findKeyColon(String trimmed) {
        char quote = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (quote == 0) {
                if (c == '\'' || c == '"') {
                    quote = c;
                } else if (c == ':') {
                    if (i > 0 && (i == trimmed.length() - 1 || trimmed.charAt(i + 1) == ' ')) {
                        return i;
                    }
                }
            } else if (c == quote) {
                if (quote == '"' && i > 0 && trimmed.charAt(i - 1) == '\\') {
                    continue;
                }
                if (quote == '\'' && i + 1 < trimmed.length() && trimmed.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                quote = 0;
            }
        }
        return -1;
    }

    private static boolean isBlockScalarIndicator(String value) {
        return value.startsWith("|") || value.startsWith(">");
    }

    private static char updateQuoteState(String text, char currentQuote) {
        char quote = currentQuote;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote == 0) {
                if ((c == '\'' || c == '"') && i == 0) {
                    quote = c;
                } else if (c == '#') {
                    break;
                }
            } else if (c == quote) {
                if (quote == '"' && i > 0 && text.charAt(i - 1) == '\\') {
                    continue;
                }
                if (quote == '\'' && i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                quote = 0;
            }
        }
        return quote;
    }

    private static String stripQuotes(String s) {
        if (s.length() >= 2 && ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\"")))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }
}
