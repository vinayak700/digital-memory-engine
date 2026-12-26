package com.memory.context.engine.domain.intelligence.api;

import com.memory.context.engine.domain.intelligence.AnswerResponse;
import com.memory.context.engine.domain.intelligence.AnswerSynthesisEngine;
import com.memory.context.engine.domain.intelligence.AskRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Controller for the Intelligent Answer Engine (standard JSON + SSE streaming).
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/ask")
@RequiredArgsConstructor
public class AskController {

    private final AnswerSynthesisEngine answerEngine;

    @PostMapping
    public ResponseEntity<AnswerResponse> ask(@Valid @RequestBody AskRequest request) {
        log.debug("Received question (POST): {} mode={}", request.getQuestion(), request.getPersonaMode());
        return ResponseEntity.ok(answerEngine.ask(
                request.getQuestion(), request.getPersonaMode(), request.getSegmentId(), request.getRecentHistory()));
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter askStream(@Valid @RequestBody AskRequest request) {
        log.debug("Received streaming question: {} mode={}", request.getQuestion(), request.getPersonaMode());
        return answerEngine.askStream(
                request.getQuestion(), request.getPersonaMode(), request.getSegmentId(), request.getRecentHistory());
    }

    @GetMapping
    public ResponseEntity<AnswerResponse> askGet(
            @RequestParam("q") String question,
            @RequestParam(value = "mode", required = false, defaultValue = "STANDARD") String mode,
            @RequestParam(value = "segmentId", required = false) Long segmentId) {
        log.debug("Received question (GET): {} mode={}", question, mode);
        return ResponseEntity.ok(answerEngine.ask(question, mode, segmentId));
    }
}
