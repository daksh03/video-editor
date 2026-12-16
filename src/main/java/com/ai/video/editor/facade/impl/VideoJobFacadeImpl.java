package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.dto.VideoJobResponse;
import com.ai.video.editor.enums.VideoJobStatus;
import com.ai.video.editor.facade.VideoJobFacade;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

@Service
public class VideoJobFacadeImpl implements VideoJobFacade {
    private static final String CHESS_RESPONSE_FILE = "chess-agent-response.json";
    private static final String STATUS_FILE = "status.json";

    private ObjectMapper objectMapper;
    private Path jobsDirectory;

    @Autowired
    public void setObjectMapper(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Value("${video.jobs.directory:jobs}")
    public void setJobsDirectory(String jobsDirectory) {
        this.jobsDirectory = Path.of(jobsDirectory).toAbsolutePath().normalize();
    }

    @Override
    public VideoJobResponse receiveVideoRequest(VideoJobRequest request) {
        if (request == null || request.getJobId() == null
                || !request.getJobId().matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid jobId is required");
        }
        if (request.getChessResponse() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A chess agent response is required");
        }

        String jobId = request.getJobId();
        Path jobDirectory = jobsDirectory.resolve(jobId).normalize();
        if (!jobDirectory.startsWith(jobsDirectory)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid jobId");
        }

        try {
            Files.createDirectories(jobsDirectory);
            Files.createDirectory(jobDirectory);
        } catch (FileAlreadyExistsException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A job with this jobId already exists");
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Could not create job folder", exception);
        }

        try {
            writeStatus(jobDirectory, jobId, VideoJobStatus.RECEIVED);
            objectMapper.writerWithDefaultPrettyPrinter()
                    .writeValue(jobDirectory.resolve(CHESS_RESPONSE_FILE).toFile(), request.getChessResponse());
        } catch (IOException exception) {
            try {
                writeStatus(jobDirectory, jobId, VideoJobStatus.FAILED);
            } catch (IOException statusException) {
                exception.addSuppressed(statusException);
            }
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "Could not save the chess agent response", exception);
        }

        return new VideoJobResponse(jobId, VideoJobStatus.RECEIVED, "Job accepted");
    }

    private void writeStatus(Path jobDirectory, String jobId, VideoJobStatus status) throws IOException {
        objectMapper.writerWithDefaultPrettyPrinter()
                .writeValue(jobDirectory.resolve(STATUS_FILE).toFile(), Map.of("jobId", jobId, "status", status));
    }
}
