package com.mendhak.gpslogger.common;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.List;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

public class SerializableFIFOBufferTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static SerializableLocation loc(int i) {
        SerializableLocation l = new SerializableLocation();
        l.setLatitude(i);
        l.setLongitude(-i);
        return l;
    }

    private String path() {
        return new File(folder.getRoot(), "buffer.json").getAbsolutePath();
    }

    private static String read(String path) throws IOException {
        return new String(Files.readAllBytes(new File(path).toPath()), Charset.forName("UTF-8"));
    }

    private static void write(String path, String content) throws IOException {
        try (FileOutputStream out = new FileOutputStream(path)) {
            out.write(content.getBytes(Charset.forName("UTF-8")));
        }
    }

    private static int lineCount(String content) {
        return content.isEmpty() ? 0 : content.split("\n").length;
    }

    @Test
    public void push_AppendsOneLinePerItem() throws IOException {
        SerializableFIFOBuffer<SerializableLocation> buffer = new SerializableFIFOBuffer<>(path());
        for (int i = 0; i < 5; i++) {
            buffer.push(loc(i));
        }
        assertThat(lineCount(read(path())), is(5));
        assertThat(buffer.getSize(), is(5));
    }

    @Test
    public void reload_KeepsOrderAndSkipsRemovedItems() {
        SerializableFIFOBuffer<SerializableLocation> buffer = new SerializableFIFOBuffer<>(path());
        for (int i = 0; i < 10; i++) {
            buffer.push(loc(i));
        }
        buffer.remove(3);

        SerializableFIFOBuffer<SerializableLocation> reloaded = new SerializableFIFOBuffer<>(path());
        assertThat(reloaded.getSize(), is(7));
        List<SerializableLocation> items = reloaded.peek(7);
        for (int i = 0; i < 7; i++) {
            assertThat(items.get(i).getLatitude(), is((double) (i + 3)));
        }
    }

    @Test
    public void remove_DoesNotRewriteQueueFileForEachBatch() throws IOException {
        SerializableFIFOBuffer<SerializableLocation> buffer = new SerializableFIFOBuffer<>(path());
        for (int i = 0; i < 50; i++) {
            buffer.push(loc(i));
        }
        buffer.remove(10);
        // Processed lines stay until compaction, only the head file changes
        assertThat(lineCount(read(path())), is(50));
        assertThat(read(path() + ".head"), is("10"));
    }

    @Test
    public void remove_AllItems_EmptiesFileAndHead() throws IOException {
        SerializableFIFOBuffer<SerializableLocation> buffer = new SerializableFIFOBuffer<>(path());
        for (int i = 0; i < 5; i++) {
            buffer.push(loc(i));
        }
        buffer.remove(5);
        assertThat(buffer.isEmpty(), is(true));
        assertThat(read(path()), is(""));
        assertThat(new File(path() + ".head").exists(), is(false));

        buffer.push(loc(42));
        SerializableFIFOBuffer<SerializableLocation> reloaded = new SerializableFIFOBuffer<>(path());
        assertThat(reloaded.getSize(), is(1));
        assertThat(reloaded.peek(1).get(0).getLatitude(), is(42.0));
    }

    @Test
    public void remove_CompactsWhenManyLinesAreProcessed() throws IOException {
        SerializableFIFOBuffer<SerializableLocation> buffer = new SerializableFIFOBuffer<>(path());
        int total = SerializableFIFOBuffer.COMPACT_THRESHOLD * 2;
        for (int i = 0; i < total; i++) {
            buffer.push(loc(i));
        }
        while (buffer.getSize() > SerializableFIFOBuffer.COMPACT_THRESHOLD) {
            buffer.remove(10);
        }
        assertThat(lineCount(read(path())), is(buffer.getSize()));
        assertThat(new File(path() + ".head").exists(), is(false));

        SerializableFIFOBuffer<SerializableLocation> reloaded = new SerializableFIFOBuffer<>(path());
        assertThat(reloaded.getSize(), is(buffer.getSize()));
        assertThat(reloaded.peek(1).get(0).getLatitude(), is((double) (total - buffer.getSize())));
    }

    @Test
    public void load_SkipsLineCutShortByACrash() throws IOException {
        SerializableFIFOBuffer<SerializableLocation> buffer = new SerializableFIFOBuffer<>(path());
        buffer.push(loc(1));
        buffer.push(loc(2));
        write(path(), read(path()) + "{\"latitude\":3.0,\"longi");

        SerializableFIFOBuffer<SerializableLocation> reloaded = new SerializableFIFOBuffer<>(path());
        assertThat(reloaded.getSize(), is(2));
        // The file is cleaned up so the next item gets a line of its own
        reloaded.push(loc(4));
        SerializableFIFOBuffer<SerializableLocation> again = new SerializableFIFOBuffer<>(path());
        assertThat(again.getSize(), is(3));
        assertThat(again.peek(3).get(2).getLatitude(), is(4.0));
    }

    @Test
    public void load_ConvertsOldJsonArrayFile() throws IOException {
        write(path(), "[{\"latitude\":1.0,\"longitude\":-1.0},{\"latitude\":2.0,\"longitude\":-2.0}]");

        SerializableFIFOBuffer<SerializableLocation> buffer = new SerializableFIFOBuffer<>(path());
        assertThat(buffer.getSize(), is(2));
        assertThat(buffer.peek(2).get(1).getLatitude(), is(2.0));
        assertThat(lineCount(read(path())), is(2));

        buffer.push(loc(3));
        SerializableFIFOBuffer<SerializableLocation> reloaded = new SerializableFIFOBuffer<>(path());
        assertThat(reloaded.getSize(), is(3));
    }

    @Test
    public void load_MovesUnparseableOldFileAside() throws IOException {
        write(path(), "[{\"latitude\":1.0,");

        SerializableFIFOBuffer<SerializableLocation> buffer = new SerializableFIFOBuffer<>(path());
        assertThat(buffer.isEmpty(), is(true));
        File[] aside = folder.getRoot().listFiles((dir, name) -> name.startsWith("buffer.json.corrupt-"));
        assertThat(aside.length, is(1));

        buffer.push(loc(1));
        assertThat(new SerializableFIFOBuffer<SerializableLocation>(path()).getSize(), is(1));
    }

    @Test
    public void load_InvalidHeadFile_StartsFromFirstLine() throws IOException {
        SerializableFIFOBuffer<SerializableLocation> buffer = new SerializableFIFOBuffer<>(path());
        for (int i = 0; i < 4; i++) {
            buffer.push(loc(i));
        }
        write(path() + ".head", "garbage");
        assertThat(new SerializableFIFOBuffer<SerializableLocation>(path()).getSize(), is(4));
    }
}
