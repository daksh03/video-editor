package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.RecordingInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecordingDiscoveryFacadeImplTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void discoversSupportedFilesNewestFirstAndRejectsPathsOutsideDirectory() throws IOException {
        Path recordingsDirectory = Files.createDirectory(temporaryDirectory.resolve("recordings"));
        Path oldRecording = Files.writeString(recordingsDirectory.resolve("old.MOV"), "old");
        Path newRecording = Files.writeString(recordingsDirectory.resolve("new.mp4"), "newer");
        Files.setLastModifiedTime(oldRecording, FileTime.fromMillis(1_000));
        Files.setLastModifiedTime(newRecording, FileTime.fromMillis(2_000));
        Files.writeString(recordingsDirectory.resolve("unsupported.avi"), "ignore");
        Files.createDirectory(recordingsDirectory.resolve("directory.mkv"));

        Path externalFile = Files.writeString(temporaryDirectory.resolve("external.mov"), "outside");
        Files.createSymbolicLink(recordingsDirectory.resolve("linked.mov"), externalFile);

        List<RecordingInfo> result = new RecordingDiscoveryFacadeImpl(recordingsDirectory.toString())
                .discoverRecordings();

        assertEquals(List.of("new.mp4", "old.MOV"),
                result.stream().map(RecordingInfo::getFileName).toList());
        assertEquals(5L, result.get(0).getFileSize());
        Path realRecordingsDirectory = recordingsDirectory.toRealPath();
        assertTrue(result.stream().allMatch(recording ->
                Path.of(recording.getFilePath()).startsWith(realRecordingsDirectory)));
    }

    @Test
    void returnsEmptyListWhenRecordingDirectoryIsMissing() throws IOException {
        List<RecordingInfo> result = new RecordingDiscoveryFacadeImpl(
                temporaryDirectory.resolve("missing").toString()).discoverRecordings();

        assertTrue(result.isEmpty());
    }
}
