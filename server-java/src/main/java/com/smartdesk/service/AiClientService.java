package com.smartdesk.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.config.AiProperties;
import com.smartdesk.dto.CitationDto;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 调用 Python AI 服务（端口 8100）的 HTTP 客户端。
 */
@Service
public class AiClientService {

    private final AiProperties aiProperties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public AiClientService(AiProperties aiProperties, ObjectMapper objectMapper) {
        this.aiProperties = aiProperties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(1L, aiProperties.getConnectTimeoutSeconds())))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public PythonQaPayload ask(String question) throws IOException, InterruptedException {
        String body = objectMapper.writeValueAsString(Map.of("question", question));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(aiProperties.getBaseUrl().replaceAll("/+$", "") + "/api/qa"))
                .timeout(Duration.ofSeconds(Math.max(1L, aiProperties.getTimeoutSeconds())))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Python AI 服务返回异常状态码 " + response.statusCode() + ": " + response.body());
        }
        return objectMapper.readValue(response.body(), PythonQaPayload.class);
    }

    public Map<String, Object> reindex(List<String> onlineFilePaths) throws IOException, InterruptedException {
        String body = objectMapper.writeValueAsString(Map.of("file_paths", onlineFilePaths));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(aiProperties.getBaseUrl().replaceAll("/+$", "") + "/api/kb/reindex"))
                .timeout(Duration.ofSeconds(Math.max(10L, aiProperties.getTimeoutSeconds())))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("AI 重建索引失败，状态码 " + response.statusCode() + ": " + response.body());
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = objectMapper.readValue(response.body(), Map.class);
        return result;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PythonQaPayload(
            String answer,
            List<CitationDto> citations,
            boolean refused,
            String reason,
            String model,
            @JsonProperty("max_similarity") double maxSimilarity
    ) {
    }

    public PythonTriagePayload triage(String title, String description) throws IOException, InterruptedException {
        String body = objectMapper.writeValueAsString(Map.of(
                "title", title,
                "description", description
        ));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(aiProperties.getBaseUrl().replaceAll("/+$", "") + "/api/triage"))
                .timeout(Duration.ofSeconds(Math.max(1L, aiProperties.getTimeoutSeconds())))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Python AI 分诊服务返回异常状态码 " + response.statusCode() + ": " + response.body());
        }
        return objectMapper.readValue(response.body(), PythonTriagePayload.class);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PythonTriagePayload(
            String category,
            String priority,
            @JsonProperty("assignee_role") String assigneeRole,
            String summary,
            String reason
    ) {
    }

    public void indexTicket(Long ticketId, String title, String description, String status, String category)
            throws IOException, InterruptedException {
        Map<String, Object> payload = Map.of(
                "ticket_id", ticketId,
                "title", title,
                "description", description,
                "status", status != null ? status : "NEW",
                "category", category != null ? category : "OTHER"
        );
        String body = objectMapper.writeValueAsString(payload);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(aiProperties.getBaseUrl().replaceAll("/+$", "") + "/api/tickets/index"))
                .timeout(Duration.ofSeconds(Math.max(1L, aiProperties.getTimeoutSeconds())))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Python 工单索引接口返回异常状态码 " + response.statusCode() + ": " + response.body());
        }
    }

    public PythonSimilarPayload findSimilarTickets(Long ticketId, String title, String description, int topK)
            throws IOException, InterruptedException {
        Map<String, Object> payload = Map.of(
                "ticket_id", ticketId,
                "title", title,
                "description", description,
                "top_k", topK
        );
        String body = objectMapper.writeValueAsString(payload);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(aiProperties.getBaseUrl().replaceAll("/+$", "") + "/api/tickets/similar"))
                .timeout(Duration.ofSeconds(Math.max(1L, aiProperties.getTimeoutSeconds())))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Python 相似工单检索返回异常状态码 " + response.statusCode() + ": " + response.body());
        }
        return objectMapper.readValue(response.body(), PythonSimilarPayload.class);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PythonSimilarHit(
            @JsonProperty("ticket_id") Long ticketId,
            double similarity
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PythonSimilarPayload(
            List<PythonSimilarHit> items
    ) {
    }

    public PythonDraftPayload draftReply(String title, String description)
            throws IOException, InterruptedException {
        String body = objectMapper.writeValueAsString(Map.of(
                "title", title,
                "description", description
        ));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(aiProperties.getBaseUrl().replaceAll("/+$", "") + "/api/draft"))
                .timeout(Duration.ofSeconds(Math.max(1L, aiProperties.getTimeoutSeconds())))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Python 回复草稿服务返回异常状态码 " + response.statusCode() + ": " + response.body());
        }
        return objectMapper.readValue(response.body(), PythonDraftPayload.class);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PythonDraftPayload(
            String draft,
            List<CitationDto> citations,
            @JsonProperty("refused_grounding") boolean refusedGrounding,
            String model
    ) {
    }
}
