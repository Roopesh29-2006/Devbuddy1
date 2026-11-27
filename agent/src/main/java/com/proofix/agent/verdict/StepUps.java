package com.proofix.agent.verdict;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The step-ups that ran in this chat, by page (the latest one per page counts). Filled from each
 * {@code run_stepup} result as it returns, and from the saved chat on {@code --resume}.
 */
public final class StepUps {

    private final Map<String, List<Map<?, ?>>> latest = new LinkedHashMap<>();
    private final Map<String, Integer> secondsPerLevel = new LinkedHashMap<>();

    /** Records a {@code run_stepup} result if it ran. */
    public synchronized void add(Map<?, ?> result) {
        if (!Boolean.TRUE.equals(result.get("ran")) || !(result.get("page") instanceof String page)
                || !(result.get("levels") instanceof List<?> levels) || levels.isEmpty()) {
            return;
        }
        latest.put(page, levels.stream().filter(Map.class::isInstance).<Map<?, ?>>map(Map.class::cast).toList());
        if (result.get("secondsPerLevel") instanceof Number n) secondsPerLevel.put(page, n.intValue());
        else secondsPerLevel.remove(page);
    }

    /** The seconds per level of the latest step-up of {@code page} in this chat, or null. */
    public synchronized Integer secondsPerLevel(String page) {
        return secondsPerLevel.get(page);
    }

    /** The levels of the latest step-up of {@code page} in this chat, or null. */
    public synchronized List<Map<?, ?>> levels(String page) {
        return latest.get(page);
    }

    public synchronized Map<String, List<Map<?, ?>>> all() {
        return new LinkedHashMap<>(latest);
    }

    /** The code's verdict line for {@code page} against {@code target}. */
    public String verdict(String page, int target) {
        List<Map<?, ?>> l = levels(page);
        return l == null ? Verdict.none(page, target) : Verdict.line(l, target);
    }
}
