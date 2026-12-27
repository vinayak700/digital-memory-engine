package com.memory.context.engine.domain.intelligence.api;

import com.memory.context.engine.domain.intelligence.AnswerResponse;
import com.memory.context.engine.domain.intelligence.AnswerSynthesisEngine;
import com.memory.context.engine.domain.intelligence.AskRequest;
import com.memory.context.engine.domain.intelligence.AskThreadService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

/**
 * Controller for the Intelligent Answer Engine (standard JSON + SSE streaming)
 * and encrypted cross-device working memory threads.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/ask")
@RequiredArgsConstructor
public class AskController {

    private final AnswerSynthesisEngine answerEngine;
    private final AskThreadService askThreadService;

    public record CreateThreadRequest(String title, Long segmentId) {}

    @PostMapping
    public ResponseEntity<AnswerResponse> ask(@Valid @RequestBody AskRequest request) {
        int qLen = request.getQuestion() == null ? 0 : request.getQuestion().length();
        log.debug("Received question (POST): qLen={} mode={} threadId={}",
                qLen, request.getPersonaMode(), request.getThreadId());
        return ResponseEntity.ok(answerEngine.ask(
                request.getQuestion(), request.getPersonaMode(), request.getSegmentId(),
                request.getRecentHistory(), request.getThreadId()));
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter askStream(@Valid @RequestBody AskRequest request) {
        int qLen = request.getQuestion() == null ? 0 : request.getQuestion().length();
        log.debug("Received streaming question: qLen={} mode={} threadId={}",
                qLen, request.getPersonaMode(), request.getThreadId());
        return answerEngine.askStream(
                request.getQuestion(), request.getPersonaMode(), request.getSegmentId(),
                request.getRecentHistory(), request.getThreadId());
    }

    @GetMapping
    public ResponseEntity<AnswerResponse> askGet(
            @RequestParam("q") String question,
            @RequestParam(value = "mode", required = false, defaultValue = "STANDARD") String mode,
            @RequestParam(value = "segmentId", required = false) Long segmentId) {
        int qLen = question == null ? 0 : question.length();
        log.debug("Received question (GET): qLen={} mode={}", qLen, mode);
        return ResponseEntity.ok(answerEngine.ask(question, mode, segmentId));
    }

    @GetMapping("/threads")
    public ResponseEntity<List<AskThreadService.ThreadSummary>> listThreads(
            @RequestParam(defaultValue = "20") int limit) {
        return ResponseEntity.ok(askThreadService.listThreads(currentUser(), limit));
    }

    @PostMapping("/threads")
    public ResponseEntity<AskThreadService.ThreadSummary> createThread(
            @RequestBody(required = false) CreateThreadRequest request) {
        String title = request != null ? request.title() : null;
        Long segmentId = request != null ? request.segmentId() : null;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(askThreadService.createThread(currentUser(), title, segmentId));
    }

    @GetMapping("/threads/{threadId}")
    public ResponseEntity<AskThreadService.ThreadDetail> getThread(@PathVariable long threadId) {
        return ResponseEntity.ok(askThreadService.getThread(currentUser(), threadId));
    }

    @DeleteMapping("/threads/{threadId}")
    public ResponseEntity<Map<String, Object>> deleteThread(@PathVariable long threadId) {
        askThreadService.deleteThread(currentUser(), threadId);
        return ResponseEntity.ok(Map.of("deleted", true, "threadId", threadId));
    }

    private String currentUser() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }
}
