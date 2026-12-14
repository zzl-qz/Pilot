// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.settings;

import java.io.IOException;
import java.util.Optional;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.kit.util.Checks;
import com.pilot.server.api.ApiErrors;
import com.pilot.server.settings.AppearanceSettings.BackgroundPayloadTooLargeException;
import com.pilot.server.settings.AppearanceSettings.BackgroundSnapshot;
import com.pilot.server.settings.AppearanceSettings.BackgroundUpdate;
import com.pilot.server.settings.AppearanceSettings.StoredBackgroundFile;
import com.pilot.server.settings.AppearanceSettings.UploadPayload;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** 工作台外观与自定义背景图接口：在 {@code .pilot} 持久化，供 Web 与桌面端共享。 */
@RestController
@RequestMapping("/api/settings/appearance")
@RequiredArgsConstructor
@Slf4j
public class AppearanceSettingsController {
    private final AppearanceSettings appearanceSettings;

    /**
     * 读取当前背景图配置与自定义图片状态。
     *
     * <p>示例：{@code BackgroundSnapshot snapshot = controller.readAppearance();}
     */
    @GetMapping
    public BackgroundSnapshot readAppearance() {
        return appearanceSettings.readSnapshot();
    }

    /**
     * 更新背景模式、内置壁纸、显示范围、可见度或模糊度设置。
     *
     * <p>示例：{@code controller.updateAppearance(new BackgroundUpdate("preset", "aurora-mist", "thread", 35, 4, null));}
     */
    @PutMapping
    public BackgroundSnapshot updateAppearance(@RequestBody(required = false) BackgroundUpdate request) {
        BackgroundUpdate validRequest =
            Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        return appearanceSettings.updateSettings(validRequest);
    }

    /**
     * 上传并校验自定义背景图片（PNG / JPEG / WebP / GIF，最大 10 MB）。
     *
     * <p>示例：{@code controller.uploadBackground(file, "sky");}
     */
    @PostMapping(value = "/background", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> uploadBackground(@RequestParam("file") MultipartFile file,
        @RequestParam(value = "recommendedAccent", required = false) String recommendedAccent) {
        if (file.getSize() > AppearanceSettings.MAX_BACKGROUND_BYTES) {
            return ApiErrors.message(HttpStatus.PAYLOAD_TOO_LARGE, "背景图片大小超过上限（最大允许 10 MB）");
        }
        try {
            byte[] bytes = file.getBytes();
            UploadPayload payload = new UploadPayload(bytes, file.getOriginalFilename(), recommendedAccent);
            return ResponseEntity.ok(appearanceSettings.saveCustomBackground(payload));
        } catch (BackgroundPayloadTooLargeException tooLarge) {
            return ApiErrors.message(HttpStatus.PAYLOAD_TOO_LARGE, tooLarge.getMessage());
        } catch (IllegalArgumentException invalidArgument) {
            return ApiErrors.message(HttpStatus.BAD_REQUEST, invalidArgument.getMessage());
        } catch (IOException ioError) {
            log.warn("读取上传的背景图片失败（文件名：{}）：{}", file.getOriginalFilename(), ioError.getMessage(), ioError);
            return ApiErrors.message(HttpStatus.INTERNAL_SERVER_ERROR, "读取上传的背景图片失败，请重试");
        }
    }

    /**
     * 删除已保存的自定义背景图片并恢复默认纯色背景。
     *
     * <p>示例：{@code BackgroundSnapshot snapshot = controller.deleteBackground();}
     */
    @DeleteMapping("/background")
    public BackgroundSnapshot deleteBackground() {
        return appearanceSettings.clearCustomBackground();
    }

    /**
     * 读取当前已持久化的自定义背景图片二进制内容。
     *
     * <p>示例：{@code ResponseEntity<Resource> response = controller.readBackgroundImage("v1");}
     */
    @GetMapping("/background")
    public ResponseEntity<Resource> readBackgroundImage(@RequestParam(value = "v", required = false) String version) {
        Optional<StoredBackgroundFile> stored = appearanceSettings.resolveCustomBackgroundFile();
        if (stored.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未配置自定义背景图片");
        }
        StoredBackgroundFile file = stored.get();
        boolean isVersionMatched = version != null && !version.isBlank() && version.equals(file.version());
        String cacheHeader = isVersionMatched ? "private, max-age=31536000, immutable" : "private, no-cache";
        return ResponseEntity.ok().header("X-Content-Type-Options", "nosniff").header("Cache-Control", cacheHeader)
            .contentType(MediaType.parseMediaType(file.mimeType())).body(new FileSystemResource(file.path()));
    }
}
