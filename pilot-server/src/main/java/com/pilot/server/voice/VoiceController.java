package com.pilot.server.voice;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.pilot.kit.util.Checks;
import com.pilot.server.api.ApiErrors;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/voice")
@RequiredArgsConstructor
public class VoiceController {
    private static final int MAX_TEXT_LENGTH = 20000;
    private final VoiceService voice;

    public record CorrectRequest(String text, List<String> terms, String cursorText, String recentContext) {
    }

    @GetMapping("/settings")
    public VoiceService.Settings settings() {
        return voice.settings();
    }

    @PutMapping("/settings")
    public VoiceService.Settings update(@RequestBody VoiceService.Update update) {
        return voice.update(update);
    }

    @PostMapping(value = "/transcriptions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, String>> transcribe(@RequestParam("file") MultipartFile file,
        @RequestParam(value = "prompt", required = false) String prompt,
        @RequestParam(value = "terms", required = false) String terms,
        @RequestParam(value = "cursorText", required = false) String cursorText,
        @RequestParam(value = "recentContext", required = false) String recentContext) throws IOException {
        if (voice.limits().exceedsUploadLimit(file.getSize())) {
            return ApiErrors.message(HttpStatus.PAYLOAD_TOO_LARGE, voice.limits().uploadLimitMessage());
        }
        List<String> termsList = VoiceContextBuilder.parseTerms(terms);
        String effectivePrompt = VoiceContextBuilder.buildPrompt(prompt, termsList, recentContext, cursorText);
        List<String> glossaryTerms = VoiceContextBuilder.extractTermsFromContext(termsList, recentContext, cursorText);
        VoiceService.TranscriptionResult result =
            voice.transcribeDetailed(file.getBytes(), file.getContentType(), effectivePrompt, glossaryTerms);
        return ResponseEntity.ok(Map.of("text", result.text(), "rawText", result.rawText(), "contextApplied",
            String.valueOf(!effectivePrompt.isBlank())));
    }

    @PostMapping("/correct")
    public ResponseEntity<Map<String, String>> correct(@RequestBody CorrectRequest request) {
        String rawText = request == null || request.text() == null ? "" : request.text().strip();
        Checks.isTrue(!rawText.isEmpty(), () -> new IllegalArgumentException("待纠偏文字不能为空"));
        Checks.isTrue(rawText.length() <= MAX_TEXT_LENGTH, () -> new IllegalArgumentException("待纠偏文字过长"));
        List<String> explicitTerms = request.terms() == null ? List.of() : request.terms();
        List<String> combinedTerms =
            VoiceContextBuilder.extractTermsFromContext(explicitTerms, request.recentContext(), request.cursorText());
        String corrected = VoiceContextBuilder.applyGlossaryCorrection(rawText, combinedTerms);
        return ResponseEntity
            .ok(Map.of("text", corrected, "rawText", rawText, "changed", String.valueOf(!corrected.equals(rawText))));
    }
}
