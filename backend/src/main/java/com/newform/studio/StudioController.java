package com.newform.studio;

import org.springframework.http.MediaType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.util.Map;

@RestController
@RequestMapping("/api/studio")
@ConditionalOnProperty(name = "studio.legacy-lab.enabled", havingValue = "true", matchIfMissing = true)
class StudioController {
    private final BorrowStudio studio;
    private final ModelDrafts model;

    StudioController(BorrowStudio studio, ModelDrafts model) {
        this.studio = studio;
        this.model = model;
    }

    @GetMapping("/status")
    Map<String, Boolean> status() {
        return Map.of("modelConfigured", model.configured());
    }

    @PostMapping(value = "/preview", consumes = MediaType.APPLICATION_JSON_VALUE)
    BorrowStudio.Preview preview(@RequestBody JsonNode spec) {
        return studio.preview(spec);
    }

    @PostMapping(value = "/generate", consumes = MediaType.APPLICATION_JSON_VALUE)
    BorrowStudio.Preview generate(@RequestBody JsonNode request) {
        var text = request.path("text");
        if (request.size() != 1 || !text.isString() || text.asString().isBlank() || text.asString().length() > 4000) {
            throw new IllegalArgumentException("请提供 1～4000 字的业务说明。");
        }
        return model.generate(text.asString());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> invalid(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> malformed() {
        return ResponseEntity.badRequest().body(Map.of("message", "请提交有效的 JSON，不能重复字段或附加其他内容。"));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> failed(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", e.getReason()));
    }
}
