// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.settings;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.pilot.server.security.LocalControlGuard;

/** {@link AppearanceSettingsController} 接口契约测试。 */
@SpringBootTest(properties = {"pilot.store=memory", "pilot.browser.enabled=false", "pilot.web-search.local=false"})
@AutoConfigureMockMvc
class AppearanceSettingsControllerTest {
    private static final Path DATA = Path.of(System.getProperty("java.io.tmpdir"), "pilot-appearance-api-test");

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("pilot.data.dir", DATA::toString);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AppearanceSettings appearanceSettings;

    @Autowired
    private LocalControlGuard controlGuard;

    @BeforeEach
    void resetAppearance() {
        appearanceSettings.clearCustomBackground();
        appearanceSettings.updateSettings(new AppearanceSettings.BackgroundUpdate("none", "", "thread", 60, 0, ""));
    }

    @Test
    void updatesPresetFullClarityAndEnforcesControlToken() throws Exception {
        mockMvc.perform(get("/api/settings/appearance")).andExpect(status().isOk())
            .andExpect(jsonPath("$.mode").value("none")).andExpect(jsonPath("$.hasCustomImage").value(false));

        mockMvc.perform(put("/api/settings/appearance").contentType(MediaType.APPLICATION_JSON)
            .content("{\"mode\":\"preset\",\"presetId\":\"aurora-mist\"}")).andExpect(status().isForbidden());

        mockMvc.perform(put("/api/settings/appearance").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
            .contentType(MediaType.APPLICATION_JSON).content(
                "{\"mode\":\"preset\",\"presetId\":\"aurora-mist\",\"scope\":\"workbench\",\"opacity\":45,\"blur\":8}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("preset"))
            .andExpect(jsonPath("$.presetId").value("aurora-mist")).andExpect(jsonPath("$.scope").value("workbench"))
            .andExpect(jsonPath("$.opacity").value(45)).andExpect(jsonPath("$.blur").value(8))
            .andExpect(jsonPath("$.recommendedAccent").value("sky"));

        mockMvc
            .perform(put("/api/settings/appearance").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
                .contentType(MediaType.APPLICATION_JSON).content("{\"opacity\":100,\"blur\":0}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.opacity").value(100))
            .andExpect(jsonPath("$.blur").value(0));
    }

    @Test
    void uploadsServesAndDeletesCustomBackgroundImage() throws Exception {
        byte[] pngBytes = createSamplePng();
        String version = uploadSampleBackground(pngBytes);
        mockMvc.perform(get("/api/settings/appearance/background").param("v", version)).andExpect(status().isOk())
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("Cache-Control", containsString("immutable")))
            .andExpect(content().contentType(MediaType.IMAGE_PNG)).andExpect(content().bytes(pngBytes));

        mockMvc
            .perform(delete("/api/settings/appearance/background").header(LocalControlGuard.HEADER_NAME,
                controlGuard.token()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("none"))
            .andExpect(jsonPath("$.hasCustomImage").value(false));

        mockMvc.perform(get("/api/settings/appearance/background")).andExpect(status().isNotFound());
    }

    private String uploadSampleBackground(byte[] pngBytes) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "wallpaper.png", "image/png", pngBytes);
        MvcResult result = mockMvc
            .perform(multipart("/api/settings/appearance/background").file(file).param("recommendedAccent", "violet")
                .header(LocalControlGuard.HEADER_NAME, controlGuard.token()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("custom"))
            .andExpect(jsonPath("$.hasCustomImage").value(true))
            .andExpect(jsonPath("$.customImageName").value("wallpaper.png"))
            .andExpect(jsonPath("$.recommendedAccent").value("violet")).andReturn();
        return extractJsonString(result.getResponse().getContentAsString(), "customImageVersion");
    }

    @Test
    void rejectsInvalidUploadedFiles() throws Exception {
        MockMultipartFile svgFile = new MockMultipartFile("file", "bad.svg", "image/svg+xml",
            "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".getBytes(StandardCharsets.UTF_8));
        mockMvc
            .perform(multipart("/api/settings/appearance/background").file(svgFile)
                .header(LocalControlGuard.HEADER_NAME, controlGuard.token()))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message", containsString("不支持")));

        MockMultipartFile brokenFile =
            new MockMultipartFile("file", "broken.png", "image/png", "corrupted".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/settings/appearance/background").file(brokenFile)
            .header(LocalControlGuard.HEADER_NAME, controlGuard.token())).andExpect(status().isBadRequest());

        byte[] tooLarge = new byte[(int)AppearanceSettings.MAX_BACKGROUND_BYTES + 1];
        MockMultipartFile oversized = new MockMultipartFile("file", "huge.png", "image/png", tooLarge);
        mockMvc.perform(multipart("/api/settings/appearance/background").file(oversized)
            .header(LocalControlGuard.HEADER_NAME, controlGuard.token())).andExpect(status().isPayloadTooLarge());
    }

    @Test
    void rejectsInvalidSettingsUpdates() throws Exception {
        mockMvc
            .perform(put("/api/settings/appearance").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"custom\"}"))
            .andExpect(status().isBadRequest());

        mockMvc
            .perform(put("/api/settings/appearance").header(LocalControlGuard.HEADER_NAME, controlGuard.token())
                .contentType(MediaType.APPLICATION_JSON).content("{\"opacity\":101}"))
            .andExpect(status().isBadRequest());
    }

    private static byte[] createSamplePng() throws IOException {
        BufferedImage image = new BufferedImage(12, 12, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(new Color(110, 70, 210));
        graphics.fillRect(0, 0, 12, 12);
        graphics.dispose();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }

    private static String extractJsonString(String json, String fieldName) {
        String marker = "\"" + fieldName + "\":\"";
        int start = json.indexOf(marker);
        if (start < 0) {
            return "";
        }
        int valueStart = start + marker.length();
        int valueEnd = json.indexOf('"', valueStart);
        return valueEnd > valueStart ? json.substring(valueStart, valueEnd) : "";
    }
}
