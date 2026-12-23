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

/**
 * 语音转写配置、音频上传转写与浏览器端文本术语纠偏接口。
 */
@RestController
@RequestMapping("/api/voice")
public class VoiceController {

    private static final int MAX_TEXT_LENGTH = 20_000; // 单次术语纠偏文本字符上限

    private final VoiceService voice; // 语音转写服务

    public VoiceController(VoiceService voice) {
        this.voice = Checks.isNotNull(voice, "voice 不能为空");
    }

    public record CorrectRequest(String text, List<String> terms, String cursorText, String recentContext) {
    }

    /** 读取当前语音配置、实际生效端点与本地离线引擎状态 */
    @GetMapping("/settings")
    public VoiceService.Settings settings() {
        return voice.settings();
    }

    /** 更新语音端点、模型、密钥或识别方式 */
    @PutMapping("/settings")
    public VoiceService.Settings update(@RequestBody VoiceService.Update update) {
        return voice.update(update);
    }

    /** 上传录音并结合项目上下文提示词与术语表执行转写 */
    @PostMapping(value = "/transcriptions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, String>> transcribe(@RequestParam("file") MultipartFile file,
        @RequestParam(value = "prompt", required = false) String prompt,
        @RequestParam(value = "terms", required = false) String terms,
        @RequestParam(value = "cursorText", required = false) String cursorText,
        @RequestParam(value = "recentContext", required = false) String recentContext) throws IOException {
        Checks.isNotNull(file, "录音文件不能为空");
        if (voice.limits().exceedsUploadLimit(file.getSize())) {
            return ApiErrors.message(HttpStatus.PAYLOAD_TOO_LARGE, voice.limits().uploadLimitMessage());
        }

        List<String> termsList = VoiceContextBuilder.parseTerms(terms);
        String effectivePrompt = VoiceContextBuilder.buildPrompt(prompt, termsList, recentContext, cursorText);
        List<String> glossaryTerms = VoiceContextBuilder.extractTermsFromContext(termsList, recentContext, cursorText);
        VoiceService.TranscriptionResult result =
            voice.transcribeDetailed(file.getBytes(), file.getContentType(), effectivePrompt, glossaryTerms);
        return ResponseEntity.ok(Map.of("text", result.getText(), "rawText", result.getRawText(), "contextApplied",
            String.valueOf(!effectivePrompt.isBlank())));
    }

    /** 对浏览器或外部语音识别结果执行确定性项目术语纠偏 */
    @PostMapping("/correct")
    public ResponseEntity<Map<String, String>> correct(@RequestBody CorrectRequest request) {
        String rawText = Checks.isNotBlank(request == null ? null : request.text(), "待纠偏文字不能为空");
        Checks.isTrue(rawText.length() <= MAX_TEXT_LENGTH, "待纠偏文字过长");

        List<String> explicitTerms = request.terms() == null ? List.of() : request.terms();
        List<String> combinedTerms =
            VoiceContextBuilder.extractTermsFromContext(explicitTerms, request.recentContext(), request.cursorText());
        String corrected = VoiceContextBuilder.applyGlossaryCorrection(rawText, combinedTerms);
        return ResponseEntity
            .ok(Map.of("text", corrected, "rawText", rawText, "changed", String.valueOf(!corrected.equals(rawText))));
    }
}
