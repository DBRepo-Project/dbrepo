package at.ac.tuwien.ifs.dbrepo.readable;

import org.jooq.Clause;
import org.jooq.DSLContext;
import org.jooq.Name;
import org.jooq.SQLDialect;
import org.jooq.Sequence;
import org.jooq.Table;
import org.jooq.VisitListener;
import org.jooq.conf.ParseUnknownFunctions;
import org.jooq.conf.ParseUnsupportedSyntax;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultConfiguration;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Finds the tables and views a subset query reads from. It understands only the read-only SQL that DBRepo generates
 * for subsets; anything else is rejected, so that a caller can fail closed.
 */
final class SourceExtractor {

    private static final Set<String> GROUPS = Set.of("IN", "EXISTS", "AND", "OR", "NOT", "WHERE", "ON", "FROM",
            "JOIN", "SELECT", "DISTINCT", "AS", "UNION", "ALL");

    private static final Pattern TIMESTAMP_LITERAL = Pattern.compile(
            "'[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{6})?'");

    private static final DSLContext PARSER_DSL = DSL.using(SQLDialect.MARIADB, new Settings()
            .withParseDialect(SQLDialect.MARIADB)
            .withParseUnsupportedSyntax(ParseUnsupportedSyntax.FAIL)
            .withParseUnknownFunctions(ParseUnknownFunctions.FAIL));

    private SourceExtractor() {
    }

    /**
     * @param sql The normalized subset query.
     * @return The qualified names of every table reference in the query, possibly empty.
     * @throws IllegalArgumentException The query is missing, cannot be parsed, or uses a clause outside the supported
     *                                  read-only form.
     */
    static Set<Name> sources(String sql) {
        final Set<Name> sources = new HashSet<>();
        try {
            final var select = PARSER_DSL.parser().parseSelect(analysisQuery(sql));
            final DefaultConfiguration configuration = new DefaultConfiguration();
            configuration.set(SQLDialect.MARIADB);
            configuration.set(VisitListener.onVisitStart(context -> {
                if (context.queryPart() instanceof Sequence<?>) {
                    throw new IllegalArgumentException("Unsupported sequence");
                }
                final Clause[] clauses = context.clauses();
                if (context.queryPart() instanceof Table<?> table && clauses.length > 0 &&
                        clauses[clauses.length - 1] == Clause.TABLE_REFERENCE) {
                    sources.add(table.getQualifiedName());
                }
            }));
            DSL.using(configuration).render(select);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Failed to parse query: " + e.getMessage(), e);
        }
        return sources;
    }

    /**
     * The OSS parser cannot read MariaDB's temporal clause. Remove only the generated literal form for analysis;
     * execution always uses the original query. Legacy SQL outside this supported read-only subset fails closed.
     */
    private static String analysisQuery(String sql) {
        final List<Token> tokens = tokenize(sql);
        StringBuilder analysis = null;
        if (!tokens.isEmpty() && tokens.getLast().text().equals(";")) {
            analysis = new StringBuilder(sql);
            analysis.setCharAt(tokens.getLast().start(), ' ');
        }
        for (int i = 0; i < tokens.size(); i++) {
            final Token token = tokens.get(i);
            if (!token.identifier()) {
                if (token.text().equals("@")) {
                    throw new IllegalArgumentException("Unsupported query clause");
                }
                continue;
            }
            final String word = token.text().toUpperCase(Locale.ROOT);
            if (word.equals("FOR")) {
                if (i + 5 >= tokens.size() || !tokens.get(i + 1).text().equalsIgnoreCase("SYSTEM_TIME") ||
                        !tokens.get(i + 2).text().equalsIgnoreCase("AS") ||
                        !tokens.get(i + 3).text().equalsIgnoreCase("OF") ||
                        !tokens.get(i + 4).text().equalsIgnoreCase("TIMESTAMP") ||
                        !TIMESTAMP_LITERAL.matcher(tokens.get(i + 5).text()).matches()) {
                    throw new IllegalArgumentException("Unsupported temporal or locking clause");
                }
                if (analysis == null) {
                    analysis = new StringBuilder(sql);
                }
                for (int j = token.start(); j < tokens.get(i + 5).end(); j++) {
                    analysis.setCharAt(j, ' ');
                }
                i += 5;
            } else if (word.equals("INTO") || word.equals("LOCK")) {
                throw new IllegalArgumentException("Unsupported query clause");
            } else if (i + 1 < tokens.size() && tokens.get(i + 1).text().equals("(")) {
                if (!GROUPS.contains(word) ||
                        (i > 0 && tokens.get(i - 1).text().equals("."))) {
                    throw new IllegalArgumentException("Unsupported function");
                }
            }
        }
        return analysis == null ? sql : analysis.toString();
    }

    private static List<Token> tokenize(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("Missing query");
        }
        final List<Token> tokens = new ArrayList<>();
        for (int i = 0; i < sql.length();) {
            final char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            final int start = i++;
            final boolean identifier = Character.isLetterOrDigit(c) || c == '_' || c == '`';
            if (c == '\'' || c == '`') {
                boolean closed = false;
                while (i < sql.length()) {
                    final char next = sql.charAt(i++);
                    if (next == '\\') {
                        // NO_BACKSLASH_ESCAPES changes quote boundaries. Do not guess the connection SQL mode.
                        throw new IllegalArgumentException("Unsupported backslash escape");
                    } else if (next == c) {
                        if (i < sql.length() && sql.charAt(i) == c) {
                            i++;
                        } else {
                            closed = true;
                            break;
                        }
                    }
                }
                if (!closed) {
                    throw new IllegalArgumentException("Unterminated quoted token");
                }
            } else if (c == '"' || c == '#' ||
                    (i < sql.length() && ((c == '/' && sql.charAt(i) == '*') || (c == '-' && sql.charAt(i) == '-')))) {
                // Generated SQL has no comments. Reject all forms, including MariaDB executable comments.
                throw new IllegalArgumentException("Unsupported comment or quoting");
            } else if (identifier) {
                while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
                    i++;
                }
            }
            tokens.add(new Token(sql.substring(start, i), start, i, identifier));
        }
        return tokens;
    }

    private record Token(String text, int start, int end, boolean identifier) {
    }
}
