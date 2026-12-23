package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.facade.RecordingDiscoveryFacade;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Service
@Slf4j
public class RecordingDiscoveryFacadeImpl implements RecordingDiscoveryFacade {
    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of(".mp4", ".mkv", ".mov");

    private final Path recordingDirectory;

    public RecordingDiscoveryFacadeImpl(
            @Value("${video.recording.path:recordings}") String recordingPath) {
        this.recordingDirectory = Path.of(recordingPath).toAbsolutePath().normalize();
    }

    @Override
    public List<RecordingInfo> discoverRecordings() {
        Path realDirectory;
        try {
            realDirectory = recordingDirectory.toRealPath();
            if (!Files.isDirectory(realDirectory)) {
                log.warn("Configured recordings path is not a directory: {}", recordingDirectory);
                return List.of();
            }
        } catch (IOException exception) {
            log.warn("Unable to access recordings directory {}: {}",
                    recordingDirectory, exception.getMessage());
            return List.of();
        }

        List<RecordingInfo> recordings = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(realDirectory)) {
            for (Path entry : entries) {
                if (!hasSupportedExtension(entry)) {
                    continue;
                }
                addRecording(entry, realDirectory, recordings);
            }
        } catch (IOException | DirectoryIteratorException exception) {
            log.warn("Unable to list recordings in {}: {}", realDirectory, exception.getMessage());
            return List.of();
        }

        recordings.sort(Comparator.comparingLong(RecordingInfo::getLastModified)
                .reversed()
                .thenComparing(RecordingInfo::getFileName));
        return List.copyOf(recordings);
    }

    private void addRecording(Path entry, Path realDirectory, List<RecordingInfo> recordings) {
        try {
            Path realFile = entry.toRealPath();
            if (!realFile.startsWith(realDirectory)) {
                log.warn("Ignoring recording outside configured directory: {}", entry.getFileName());
                return;
            }

            BasicFileAttributes attributes =
                    Files.readAttributes(realFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile()) {
                return;
            }

            RecordingInfo recording = new RecordingInfo();
            recording.setFileName(entry.getFileName().toString());
            recording.setFilePath(realFile.toString());
            recording.setFileSize(attributes.size());
            recording.setLastModified(attributes.lastModifiedTime().toMillis());
            recordings.add(recording);
        } catch (IOException exception) {
            log.warn("Unable to read recording {}: {}", entry.getFileName(), exception.getMessage());
        }
    }

    private boolean hasSupportedExtension(Path path) {
        String fileName = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return SUPPORTED_EXTENSIONS.stream().anyMatch(fileName::endsWith);
    }
}
