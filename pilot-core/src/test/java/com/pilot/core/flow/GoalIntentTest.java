package com.pilot.core.flow;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GoalIntentTest {
    private static final String COMPOUND_FIX_GOAL = "我们销售同事反馈客户资料分享联动拜访接待这块有两个安全/权限漏洞，挺急的，你帮我排查一下顺便全修好：\n"
        + "1. 分享出去的快照里带的接待来宾电话、邮箱还是明文露出来了。\n" + "2. 婉拒了就应该把关联接待单里给他开的代接待指派和编辑权限一并收回。\n\n"
        + "我不太懂后台代码具体分布在哪些模块和数据库查询里，你顺着业务逻辑查全一点，" + "把这几个地方都改完整、补上对应的单元测试，最后编译跑通相关测试确认没把现有功能改坏。";

    @Test
    void compoundChineseFixPromptWithResearchWordsIsNeverResearchOnly() {
        assertTrue(GoalIntent.looksLikeResearch(COMPOUND_FIX_GOAL));
        assertTrue(GoalIntent.hasActionVerb(COMPOUND_FIX_GOAL));
        assertTrue(GoalIntent.looksLikeAction(COMPOUND_FIX_GOAL));
        assertFalse(GoalIntent.isResearchOnly(COMPOUND_FIX_GOAL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"排查一下顺便全修好", "为什么接口报500，顺手处理", "登录接口报错，帮我查查在哪些模块，顺便全修好", "这几个地方在哪些模块？帮我改完整",
        "梳理一下导出流程，然后把缺的单元测试补上", "分析下哪些页面有问题，搞定它们", "订单流程有 bug，修一下", "看一下为什么编译不过，弄好后跑通测试", "把这个报错处理掉", "定位一下权限漏洞并修掉",
        "评估下这些接口，把明文手机号脱敏", "需要把婉拒后的编辑权限回收", "Explain why the login API fails and patch it",
        "Review the export flow and make sure it works", "Please hide the phone number in the share snapshot",
        "remove the deprecated endpoint", "walk through the code and resolve the NPE",
        "Why does the login API return 500? Please fix it."})
    void colloquialActionAndFixPromptsAreNeverResearchOnly(String goal) {
        assertTrue(GoalIntent.hasActionVerb(goal), goal);
        assertFalse(GoalIntent.isResearchOnly(goal), goal);
    }

    @ParameterizedTest
    @ValueSource(strings = {"客户共享手机脱敏好像不对，导出和接待单都有问题", "帮我看看客户共享手机脱敏好像不对，导出和接待单都有问题", "分析一下为什么下单页面偶尔崩溃且接口报 500",
        "The export CSV encoding looks broken and the mobile view is wrong"})
    void pureSymptomReportsAreNeverClassifiedAsResearchOnly(String goal) {
        assertTrue(GoalIntent.looksLikeSymptomReport(goal), goal);
        assertFalse(GoalIntent.isResearchOnly(goal), goal);
        assertFalse(GoalIntent.isExplicitReadOnly(goal), goal);
    }

    @ParameterizedTest
    @ValueSource(strings = {"解释一下订单状态流转流程", "分析一下有哪些解决方案", "脱敏逻辑分布在哪些模块？", "为什么这里没有修复", "怎么实现这个缓存机制？", "评估一下现有测试是否完善",
        "Explain how the dispatch module works", "Why does the cache remove stale entries?",
        "How does the service handle retries?"})
    void pureQuestionsStayResearchOnlyAndNonAction(String goal) {
        assertFalse(GoalIntent.hasActionVerb(goal), goal);
        assertFalse(GoalIntent.looksLikeAction(goal), goal);
        assertTrue(GoalIntent.isResearchOnly(goal), goal);
    }

    @ParameterizedTest
    @ValueSource(strings = {"帮我查查权限漏洞在哪些模块，先别修，不要修改文件。", "排查下哪里出错了，只看不改", "梳理一下流程，只读分析即可",
        "Find the root cause of the bug and fix nothing; do not edit any files.",
        "Review the auth code, do not modify the code.", "Investigate the failure in read-only mode"})
    void explicitReadOnlyDeclarationsWinOverActionVerbs(String goal) {
        assertTrue(GoalIntent.isExplicitReadOnly(goal), goal);
        assertTrue(GoalIntent.isResearchOnly(goal), goal);
        assertFalse(GoalIntent.looksLikeAction(goal), goal);
    }

    @ParameterizedTest
    @ValueSource(strings = {"修复登录 bug，但不要修改测试文件", "实现导出功能，不要改动代码风格", "Fix the bug but do not modify the tests",
        "make the field read-only", "别光说不动手，直接修复登录空指针"})
    void narrowRestrictionsAndUrgingPhrasesAreNotGlobalReadOnly(String goal) {
        assertFalse(GoalIntent.isExplicitReadOnly(goal), goal);
        assertFalse(GoalIntent.isResearchOnly(goal), goal);
    }
}
