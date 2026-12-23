package com.pilot.kit.provider.model;

import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

/**
 * 请求附件模型（图片或二进制内联内容）
 */
@Getter
@Setter
public class WireAttachment {

    private String mediaType = ""; // MIME 类型，如 image/png
    private String base64Data = ""; // Base64 编码的附件内容
    private String name = ""; // 原始文件名

    public WireAttachment() {
    }

    public WireAttachment(String mediaType, String base64Data, String name) {
        this.mediaType = Copies.text(mediaType);
        this.base64Data = Copies.text(base64Data);
        this.name = Copies.text(name);
    }
}
