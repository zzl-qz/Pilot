package com.pilot.core.quality;

/**
 * 单个文件在本轮修改前后的文本快照，供收尾审查对照 diff
 */
public record TextChange(String before, String after) {
}
