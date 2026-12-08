/*
 * Copyright (C) 2026 Jan-NiklasB
 *
 * This file is part of GPSLogger for Android.
 *
 * GPSLogger for Android is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 2 of the License, or
 * (at your option) any later version.
 *
 * GPSLogger for Android is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with GPSLogger for Android.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.mendhak.gpslogger.common;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import com.mendhak.gpslogger.common.slf4j.Logs;
import org.slf4j.Logger;
import java.io.*;
import java.lang.reflect.Type;
import java.util.*;

/**
 * A FIFO queue that is persisted to a file, so it survives app restarts.
 * Use {@link #peek(int)} then {@link #remove(int)} to only drop items once they have been processed.
 * <p>
 * The file holds one JSON object per line, so adding an item appends a single line instead of
 * rewriting the whole queue, which matters when the server is unreachable and the queue grows.
 * Removed items stay in the file: {@code <file>.head} stores how many lines at its start were
 * already processed, and the file is compacted when the queue is empty or enough lines piled up.
 * A crash may make an item be processed twice, but never lost.
 */
public class SerializableFIFOBuffer<T extends Serializable> {

    private ArrayDeque<T> buffer = new ArrayDeque<>();
    private static final Logger LOG = Logs.of(SerializableFIFOBuffer.class);
    private final File persistenceFile;
    private static final Map<String, SerializableFIFOBuffer<? extends Serializable>> instance = new HashMap<>();
    /** Compact the file once this many processed lines are at its start and they outnumber the pending ones. */
    static final int COMPACT_THRESHOLD = 500;
    private final File headFile;
    /** Number of lines at the start of the file that were already removed from the queue. */
    private int processedLines = 0;
    /** Set when the file may not match the queue anymore, the next change rewrites it in full. */
    private boolean rewriteNeeded = false;


    SerializableFIFOBuffer(String filePath) {
        persistenceFile = new File(filePath);
        headFile = new File(filePath + ".head");
        try {
            if (persistenceFile.exists() && persistenceFile.isFile() && persistenceFile.length() > 0) {
                LOG.debug("Load FIFO buffer from file: {}", persistenceFile.getAbsolutePath());
                loadFromFile();
            } else {
                if (!(persistenceFile.exists() && persistenceFile.isFile())) {
                    LOG.debug("FIFO buffer file does not exist, creating new file in path: {}", persistenceFile.getAbsolutePath());
                    if (!persistenceFile.createNewFile()) {
                        // Only warn, if no exception is thrown the file exists but was falsely not detected by the if-clause
                        LOG.warn("Could not create file for FIFO buffer in path (already exists): {}", persistenceFile.getAbsolutePath());
                    }
                } else {
                    LOG.debug("Persistence file for FIFO-buffer is empty");
                }
                // A leftover head file would make the next items be skipped
                deleteHeadFile();
            }
        } catch (IOException e) {
            LOG.error("Error on creation of FIFO buffer for Dawarich logging, logging will not be functional", e);
        }
    }

    @SuppressWarnings("unchecked")
    public static synchronized <T extends Serializable> SerializableFIFOBuffer<T> getInstance(String filePath) {
        if (instance.containsKey(filePath)) {
            return (SerializableFIFOBuffer<T>) instance.get(filePath);
        } else {
            SerializableFIFOBuffer<T> newInst = new SerializableFIFOBuffer<>(filePath);
            instance.put(filePath, newInst);
            return newInst;
        }
    }

    public synchronized void push(T data) {
        buffer.offer(data);
        appendToFile(data);
    }

    public synchronized T pop() {
        T data = buffer.poll();
        if (data != null) {
            persistRemoval(1);
        }
        return data;
    }

    public synchronized List<T> peek(int count) {
        List<T> items = new ArrayList<>();
        Iterator<T> it = buffer.iterator();
        while (it.hasNext() && items.size() < count) {
            items.add(it.next());
        }
        return items;
    }

    public synchronized void remove(int count) {
        int removed = 0;
        for (int i = 0; i < count && !buffer.isEmpty(); i++) {
            buffer.poll();
            removed++;
        }
        if (removed > 0) {
            persistRemoval(removed);
        }
    }

    public synchronized boolean isEmpty() {
        return buffer.isEmpty();
    }

    public synchronized int getSize() {
        return buffer.size();
    }

    /**
     * Rewrites the file with the queued items only and forgets the processed lines.
     * The head file is deleted before the new file is moved in, so a crash in between makes
     * processed items be sent again rather than pending items be skipped.
     */
    private void persistBuffer() {
        // Write to a temp file then rename, so a crash mid-write can't leave a truncated queue file
        File tempFile = new File(persistenceFile.getPath() + ".tmp");
        Gson gson = new Gson();
        try (Writer fw = new BufferedWriter(new FileWriter(tempFile))) {
            for (T item : buffer) {
                fw.write(gson.toJson(item) + "\n");
            }
        } catch (IOException ex) {
            LOG.error("IOException while persisting Fifo-Buffer object: {}", ex.getMessage());
            tempFile.delete();
            rewriteNeeded = true;
            return;
        }

        if (!deleteHeadFile() || !replaceFile(tempFile, persistenceFile)) {
            LOG.error("Could not replace FIFO buffer file {}", persistenceFile.getAbsolutePath());
            tempFile.delete();
            rewriteNeeded = true;
            return;
        }
        processedLines = 0;
        rewriteNeeded = false;
    }

    private void appendToFile(T data) {
        if (rewriteNeeded) {
            persistBuffer();
            return;
        }
        try (FileWriter fw = new FileWriter(persistenceFile, true)) {
            fw.write(new Gson().toJson(data) + "\n");
        } catch (IOException ex) {
            // The item stays queued in memory, the file is rewritten on the next change
            LOG.error("IOException while appending to Fifo-Buffer file: {}", ex.getMessage());
            rewriteNeeded = true;
        }
    }

    private void persistRemoval(int removed) {
        processedLines += removed;
        if (rewriteNeeded || buffer.isEmpty()
                || (processedLines >= COMPACT_THRESHOLD && processedLines >= buffer.size())) {
            persistBuffer();
            return;
        }
        File tempFile = new File(headFile.getPath() + ".tmp");
        try (FileWriter fw = new FileWriter(tempFile)) {
            fw.write(String.valueOf(processedLines));
        } catch (IOException ex) {
            LOG.error("IOException while persisting Fifo-Buffer head: {}", ex.getMessage());
            tempFile.delete();
            rewriteNeeded = true;
            return;
        }
        if (!replaceFile(tempFile, headFile)) {
            LOG.error("Could not replace FIFO buffer head file {}", headFile.getAbsolutePath());
            tempFile.delete();
            rewriteNeeded = true;
        }
    }

    private boolean deleteHeadFile() {
        return !headFile.exists() || headFile.delete();
    }

    private static boolean replaceFile(File source, File target) {
        // Some file systems can't rename over an existing file
        return source.renameTo(target) || (target.delete() && source.renameTo(target));
    }

    private void loadFromFile() {
        try {
            String content = readFile(persistenceFile);
            if (content.trim().startsWith("[")) {
                // Files written by older versions hold one JSON array, convert them to lines
                Type dequeTyp = new TypeToken<ArrayDeque<SerializableLocation>>() {}.getType();
                ArrayDeque<T> loaded = new Gson().fromJson(content, dequeTyp);
                if (loaded != null) {
                    buffer = loaded;
                }
                persistBuffer();
            } else {
                loadLines(content);
            }
        } catch (IOException | JsonParseException ex) {
            // Keep the unreadable file for troubleshooting, rather than overwrite it later
            File corruptFile = new File(persistenceFile.getPath() + ".corrupt-" + System.currentTimeMillis());
            LOG.error("FIFO buffer file {} could not be read, moving it to {} and starting empty",
                    persistenceFile.getAbsolutePath(), corruptFile.getName(), ex);
            if (!persistenceFile.renameTo(corruptFile)) {
                LOG.error("Could not move corrupt FIFO buffer file");
            }
            buffer.clear();
            persistBuffer();
        }
    }

    private void loadLines(String content) {
        int skip = readHeadFile();
        String[] lines = content.split("\n", -1);
        int lineCount = content.endsWith("\n") ? lines.length - 1 : lines.length;
        Type itemType = SerializableLocation.class;
        Gson gson = new Gson();
        int invalidLines = 0;
        for (int i = skip; i < lineCount; i++) {
            if (lines[i].trim().isEmpty()) {
                continue;
            }
            try {
                T item = gson.fromJson(lines[i], itemType);
                if (item != null) {
                    buffer.offer(item);
                }
            } catch (JsonParseException ex) {
                // Usually the last line, cut short when the app was killed while adding it
                invalidLines++;
            }
        }
        processedLines = Math.min(skip, lineCount);
        if (invalidLines > 0) {
            LOG.error("Skipped {} unreadable lines in FIFO buffer file {}", invalidLines, persistenceFile.getAbsolutePath());
        }
        // Clean up, so the next appended item starts on a line of its own
        if (invalidLines > 0 || !content.endsWith("\n") || skip > lineCount) {
            persistBuffer();
        }
    }

    private int readHeadFile() {
        if (!headFile.isFile()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(readFile(headFile).trim()));
        } catch (IOException | NumberFormatException ex) {
            // Sending some items twice is better than skipping any
            LOG.warn("Could not read FIFO buffer head file {}, starting from the first line", headFile.getAbsolutePath());
            return 0;
        }
    }

    private static String readFile(File file) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (Reader reader = new BufferedReader(new FileReader(file))) {
            char[] chunk = new char[8192];
            int read;
            while ((read = reader.read(chunk)) != -1) {
                sb.append(chunk, 0, read);
            }
        }
        return sb.toString();
    }
}
