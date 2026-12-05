package dev.branchbraid.platform;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class RepositorySearch {
    static final int PAGE_SIZE = 20;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern WORD_BOUNDARY = Pattern.compile(
        "(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})|(?<=[\\p{Ll}\\p{Nd}])(?=\\p{Lu})|[^\\p{L}\\p{N}]+");
    private static final Comparator<ScoredMatch> BEST_MATCH = Comparator.comparingInt(ScoredMatch::score)
        .reversed().thenComparing(item -> item.match().kind()).thenComparingInt(item -> item.match().line())
        .thenComparing(item -> item.match().label());
    private static final Comparator<ScoredFile> BEST_FILE = Comparator.comparingInt(ScoredFile::score)
        .reversed().thenComparing(item -> item.result().path());

    private RepositorySearch() {}

    static Results search(String files, String resolved, String unresolved, String query,
                          String language, Scope scope, int offset) {
        return search(JSON.readTree(files), resolved, unresolved, query, language, scope, offset);
    }

    static Results search(JsonNode files, String resolved, String unresolved, String query,
                          String language, Scope scope, int offset) {
        var term = new Term(query.strip());
        var languages = new TreeSet<String>();
        boolean sourceCoverageComplete = true;
        var candidates = new HashMap<String, Candidate>();
        for (var file : files) {
            String path = text(file, "path");
            String fileLanguage = text(file, "language");
            if (path.isEmpty() || fileLanguage.isEmpty()) continue;
            languages.add(fileLanguage);
            if (!file.has("source_excerpt") || file.path("source_excerpt_truncated").asBoolean()) {
                sourceCoverageComplete = false;
            }
            if (query.isBlank() || (!language.isBlank() && !fileLanguage.equalsIgnoreCase(language))) continue;
            var candidate = new Candidate(path, fileLanguage, new LinkedHashSet<>());
            candidates.put(path, candidate);
            if (scope == Scope.ALL || scope == Scope.FILES) {
                add(candidate, term, new Match("file", path, 0, 0, null), path, basename(path), 30);
            }
            if (scope == Scope.ALL || scope == Scope.SOURCE) {
                addSource(candidate, query.strip(), text(file, "source_excerpt"));
            }
            if (scope == Scope.ALL || scope == Scope.DEFINITIONS) {
                for (var symbol : file.path("symbols")) {
                    String name = text(symbol, "qualified_name");
                    int separator = Math.max(name.lastIndexOf('.'), Math.max(name.lastIndexOf(':'), name.lastIndexOf('#')));
                    add(candidate, term, match("definition", name, symbol, text(symbol, "kind")),
                        name, name.substring(separator + 1), 20);
                }
            }
        }
        if (!candidates.isEmpty() && (scope == Scope.ALL || scope == Scope.IMPORTS)) {
            addImports(candidates, term, resolved, true);
            addImports(candidates, term, unresolved, false);
        }
        var ranked = candidates.values().stream().filter(file -> !file.matches().isEmpty())
            .map(RepositorySearch::rank).sorted(BEST_FILE).toList();
        return new Results(ranked.stream().skip(offset).limit(PAGE_SIZE).map(ScoredFile::result).toList(),
            ranked.size(), List.copyOf(languages), sourceCoverageComplete);
    }

    private static void addSource(Candidate candidate, String query, String excerpt) {
        if (excerpt.isEmpty()) return;
        var lines = excerpt.lines().iterator();
        for (int lineNumber = 1; lines.hasNext(); lineNumber++) {
            String line = lines.next();
            // regionMatches preserves original character offsets when Unicode case folding changes length.
            for (int start = 0; start + query.length() <= line.length(); start++) {
                if (!line.regionMatches(true, start, query, 0, query.length())) continue;
                String label = line.substring(Math.max(0, start - 60), Math.min(line.length(), start + query.length() + 60));
                candidate.matches().add(new ScoredMatch(new Match("source", label, lineNumber, lineNumber, null), 75));
                break;
            }
        }
    }

    private static void addImports(Map<String, Candidate> files, Term term, String json, boolean resolved) {
        if (json == null) return;
        for (var edge : JSON.readTree(json)) {
            var candidate = files.get(text(edge, "source"));
            if (candidate == null) continue;
            String name = text(edge, "import");
            String target = resolved ? text(edge, "target") : null;
            var match = match(resolved ? "import" : "unresolved", name, edge, target);
            if (match.line() < 1 || name.isEmpty()) continue;
            int score = Math.max(term.score(name, name), target == null ? 0 : term.score(target, basename(target)));
            if (score > 0) candidate.matches().add(new ScoredMatch(match, score + (resolved ? 10 : 0)));
        }
    }

    private static Match match(String kind, String label, JsonNode node, String detail) {
        var span = node.path("span");
        int line = span.path("start_line").asInt();
        return new Match(kind, label, line, Math.max(line, span.path("end_line").asInt()), detail);
    }

    private static void add(Candidate candidate, Term term, Match match, String full, String shortName, int boost) {
        if (full.isEmpty() || (!match.kind().equals("file") && match.line() < 1)) return;
        int score = term.score(full, shortName);
        if (score > 0) candidate.matches().add(new ScoredMatch(match, score + boost));
    }

    private static ScoredFile rank(Candidate candidate) {
        var matches = candidate.matches().stream().sorted(BEST_MATCH).toList();
        return new ScoredFile(new Result(candidate.path(), candidate.language(),
            matches.stream().limit(5).map(ScoredMatch::match).toList(), matches.size()), matches.getFirst().score());
    }

    private static String basename(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static String text(JsonNode node, String key) {
        return node.path(key).asString("");
    }

    private static List<String> words(String value) {
        var tokens = new ArrayList<String>();
        for (String token : WORD_BOUNDARY.split(value)) {
            if (!token.isEmpty()) tokens.add(token.toLowerCase(Locale.ROOT));
        }
        return tokens;
    }

    private static boolean oneEditApart(String query, String candidate) {
        if (Math.abs(query.length() - candidate.length()) > 1) return false;
        String shorter = query.length() <= candidate.length() ? query : candidate;
        String longer = query.length() <= candidate.length() ? candidate : query;
        int i = 0;
        while (i < shorter.length() && shorter.charAt(i) == longer.charAt(i)) i++;
        if (shorter.length() != longer.length()) {
            return shorter.regionMatches(i, longer, i + 1, shorter.length() - i);
        }
        if (i == shorter.length()) return false;
        if (shorter.regionMatches(i + 1, longer, i + 1, shorter.length() - i - 1)) return true;
        return i + 1 < shorter.length() && shorter.charAt(i) == longer.charAt(i + 1)
            && shorter.charAt(i + 1) == longer.charAt(i)
            && shorter.regionMatches(i + 2, longer, i + 2, shorter.length() - i - 2);
    }

    private record Term(String literal, List<String> tokens) {
        Term(String query) {
            this(query.toLowerCase(Locale.ROOT), words(query));
        }

        int score(String fullName, String shortName) {
            String full = fullName.toLowerCase(Locale.ROOT);
            String leaf = shortName.toLowerCase(Locale.ROOT);
            if (full.equals(literal) || leaf.equals(literal)) return 400;
            var leafWords = words(shortName);
            if (!tokens.isEmpty() && (tokens.equals(leafWords) || tokens.equals(words(fullName)))) return 350;
            if (leaf.startsWith(literal)) return 300;
            if (full.contains(literal)) return 250;
            if (tokens.isEmpty()) return 0;
            var candidateWords = words(fullName);
            if (tokens.stream().allMatch(token -> candidateWords.stream().anyMatch(word -> word.startsWith(token)))) return 200;
            if (literal.length() >= 5 && literal.codePoints().allMatch(Character::isLetterOrDigit)
                    && (oneEditApart(literal, String.join("", leafWords))
                        || leafWords.stream().anyMatch(word -> oneEditApart(literal, word)))) return 100;
            return 0;
        }
    }

    enum Scope { ALL, FILES, DEFINITIONS, IMPORTS, SOURCE }
    private record Candidate(String path, String language, LinkedHashSet<ScoredMatch> matches) {}
    private record ScoredMatch(Match match, int score) {}
    private record ScoredFile(Result result, int score) {}
    record Match(String kind, String label, int line, int endLine, String detail) {}
    record Result(String path, String language, List<Match> matches, int matchCount) {}
    record Results(List<Result> files, int total, List<String> languages, boolean sourceCoverageComplete) {}
}
