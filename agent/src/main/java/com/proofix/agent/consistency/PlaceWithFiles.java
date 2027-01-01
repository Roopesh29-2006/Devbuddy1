package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Checker.Answer;
import com.proofix.agent.consistency.Checker.Reading;
import com.proofix.agent.consistency.DatabaseReset.ResetFailed;
import com.proofix.agent.consistency.Rules.Unusable;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** A place whose saved states hold the files of the app's copy too, not only its database. */
final class PlaceWithFiles implements PairRunner.Place {

    private final PairRunner.Place place;
    private final Path root;
    private final java.util.function.Consumer<String> hide;
    private final Path saved;
    private final SqlitePlace.Ask<List<Path>> databases;
    private final Deque<FileReset> open = new ArrayDeque<>();
    private final Set<String> changed = new TreeSet<>();
    private final Set<String> stuck = new TreeSet<>();
    private int saves;

    /** {@code root}: the folder of the copy; {@code saved}: a folder outside it that goes with the copy; {@code databases}: SQLite files, which {@code place} puts back. */
    PlaceWithFiles(PairRunner.Place place, Path root, Path saved, SqlitePlace.Ask<List<Path>> databases) {
        this(place, root, saved, databases, s -> { });
    }

    /** {@code hide}: keeps a secret out of what the app prints. */
    PlaceWithFiles(PairRunner.Place place, Path root, Path saved, SqlitePlace.Ask<List<Path>> databases, java.util.function.Consumer<String> hide) {
        this.hide = hide;
        this.place = place;
        this.root = root;
        this.saved = saved;
        this.databases = databases;
    }

    @Override
    public void hide(String secret) {
        hide.accept(secret);
    }

    @Override
    public PairRunner.Saved save() throws ResetFailed {
        PairRunner.Saved data = place.save();
        FileReset files;
        try {
            files = FileReset.take(root, saved.resolve("files-" + ++saves), databases, open.peek(), changed, stuck);
        } catch (ResetFailed e) {
            data.close();
            throw e;
        }
        open.push(files);
        return new PairRunner.Saved() {
            @Override
            public void reset() throws ResetFailed {
                data.reset();
                files.reset();
            }

            @Override
            public void close() {
                open.remove(files);
                files.close();
                data.close();
            }
        };
    }

    @Override
    public List<String> notes() {
        List<String> out = new ArrayList<>(place.notes());
        out.add("Put back before every try: the database" + (changed.isEmpty() ? "; the app wrote no files in the copy" : ", and files in: " + String.join(", ", changed)));
        if (!stuck.isEmpty()) out.add("NOT PUT BACK, because the app keeps them open: files in " + String.join(", ", stuck));
        out.add("What the app keeps in its own memory can't be put back. DevBuddy does both orders again after the runs, and says NOT RELIABLE when they no longer end the same");
        return out;
    }

    @Override
    public String baseUrl() {
        return place.baseUrl();
    }

    @Override
    public void fits(Rules rules) throws ResetFailed, Unusable {
        place.fits(rules);
    }

    @Override
    public Map<String, Reading> look(Rules rules) throws ResetFailed, Unusable {
        return place.look(rules);
    }

    @Override
    public Map<String, String> tables() throws ResetFailed {
        return place.tables();
    }

    @Override
    public Map<String, Map<String, Columns.Print>> columns(Rules rules, Set<String> tables) throws ResetFailed {
        return place.columns(rules, tables);
    }

    @Override
    public PairRunner.Reads reads() throws ResetFailed, InterruptedException {
        return place.reads();
    }

    @Override
    public void check() throws ResetFailed {
        place.check();
    }

    @Override
    public void close() {
        place.close();
    }

    @Override
    public long lockedLines() {
        return place.lockedLines();
    }

    @Override
    public Answer refusal() {
        return place.refusal();
    }
}
