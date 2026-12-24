package com.pilot.core.message;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 消息附带的二进制文件（如图片，需由模型客户端二次读取并编码；文本附件已在接入层内联进 content）
 */
public record Attachment(String name, String mimeType, String path) {

    // 文件名和类型可以补默认值，实际文件路径必须有，否则模型请求发不出附件内容
    public Attachment {
        name = Copies.trimmedOr(name, "attachment");
        mimeType = Copies.trimmedOr(mimeType, "application/octet-stream");
        Checks.isNotBlank(path, "附件路径不能为空");
    }

    public boolean image() {
        return mimeType.startsWith("image/");
    }
}
