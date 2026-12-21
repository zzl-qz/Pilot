package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

class ChineseDomainAnchorsTest {
    @Test
    void extractsBodyDomainTermsPastConversationalOpeningPreamble() {
        String prompt =
            "我们销售和接待这块客户资料有两个安全权限漏洞帮我全修好：" + "1. 拜访接待里联系方式脱敏没有生效，列表里还能看到完整号码；" + "2. 接待来宾被婉拒后，销售还能查看对方联系方式。";
        List<String> terms = ChineseDomainAnchors.extract(prompt, PreFlightLocator.MAX_DOMAIN_TERMS).stream()
            .map(ChineseDomainAnchors.DomainTerm::text).toList();

        assertTrue(terms.containsAll(List.of("拜访接待", "联系方式", "脱敏", "接待来宾", "婉拒")), "正文高信号业务词必须进入前 8 个锚点，实际: " + terms);
        for (String filler : List.of("我们销售", "接待这块", "两个安全", "权限漏洞", "全修好")) {
            assertFalse(terms.contains(filler), "口语开场白噪声不得混入锚点: " + filler + " in " + terms);
        }
    }

    @Test
    void preservesPermissionInGenuineDomainCompoundsWhileFilteringVulnerabilityFiller() {
        List<String> genuine = ChineseDomainAnchors.extract("排查客户权限和菜单权限校验逻辑", 6).stream()
            .map(ChineseDomainAnchors.DomainTerm::text).toList();
        assertTrue(genuine.contains("客户权限"), genuine.toString());
        assertTrue(genuine.contains("菜单权限"), genuine.toString());

        List<String> filler = ChineseDomainAnchors.extract("我们这块有两个安全漏洞和权限漏洞帮我全修好", 6).stream()
            .map(ChineseDomainAnchors.DomainTerm::text).toList();
        assertEquals(List.of(), filler, "纯漏洞开场白不应抽出无意义领域词");
    }

    @Test
    void ranksPromptWideTfAndBodyClausesAheadOfSingleOccurrenceOpeningTerms() {
        String prompt = "客户档案最近调整过，后面主要看合同审批和发票核销，合同审批流转后还要触发发票核销入账";
        List<String> terms =
            ChineseDomainAnchors.extract(prompt, 3).stream().map(ChineseDomainAnchors.DomainTerm::text).toList();

        assertTrue(terms.indexOf("合同审批") >= 0 && terms.indexOf("合同审批") < 2, terms.toString());
        assertTrue(terms.indexOf("发票核销") >= 0 && terms.indexOf("发票核销") < 2, terms.toString());
    }

    @Test
    void deduplicatesByGroupKeyWhenManyDistinctConceptsCompeteWhileKeepingAbbreviationExpansionsWhenSpareBudgetExists() {
        String crowded = "1. 拜访接待 2. 联系方式 3. 接待来宾 4. 客户档案 5. 合同审批 6. 发票核销 7. 渠道对账 8. 分润结算";
        List<ChineseDomainAnchors.DomainTerm> crowdedTerms = ChineseDomainAnchors.extract(crowded, 8);
        assertEquals(8, crowdedTerms.size(), crowdedTerms.toString());
        assertEquals(8, crowdedTerms.stream().map(ChineseDomainAnchors.DomainTerm::groupKey).distinct().count(),
            "高密度多业务词时应按 groupKey 去重覆盖 8 个独立概念: " + crowdedTerms);

        List<String> withAbbrev =
            ChineseDomainAnchors.extract("排查社媒账号检索异常", 6).stream().map(ChineseDomainAnchors.DomainTerm::text).toList();
        assertTrue(withAbbrev.contains("社媒账号"), withAbbrev.toString());
        assertTrue(withAbbrev.contains("社交账号"), "预算有余量时应保留简称全称扩展: " + withAbbrev);
    }

    @Test
    void returnsEmptyOnGenericNoisyPromptsAndBlankInput() {
        assertEquals(List.of(), ChineseDomainAnchors.extract(null, 8));
        assertEquals(List.of(), ChineseDomainAnchors.extract("   ", 8));
        assertEquals(List.of(), ChineseDomainAnchors.extract("拜访接待", 0));
        assertEquals(List.of(), ChineseDomainAnchors.extract("帮我看一下整体代码逻辑有没有什么问题，顺便检查一下架构和性能", 8));
    }

    @Test
    void recognizesFrontendMessageAndToastUiLineMarkersAsStructuralHits() {
        assertTrue(
            ChineseDomainAnchors.isStructuralHit("src/MailComposeDrawer.tsx", "message.success('邮件已发送');", false));
        assertTrue(ChineseDomainAnchors.isStructuralHit("src/useMailComposeCloseGuard.ts",
            "message.info('关闭窗口不会取消发送任务');", false));
        assertTrue(ChineseDomainAnchors.isStructuralHit("src/Form.tsx", "message.warning('未保存');", false));
        assertTrue(ChineseDomainAnchors.isStructuralHit("src/Form.tsx", "message.error('发送失败');", false));
        assertTrue(ChineseDomainAnchors.isStructuralHit("src/Form.jsx", "moduleText('发送成功')", false));
        assertTrue(ChineseDomainAnchors.isStructuralHit("src/Form.js", "toast('已复制')", false));
        assertTrue(
            ChineseDomainAnchors.isStructuralHit("src/Form.tsx", "notification.open({ description: '提醒' })", false));
        assertFalse(ChineseDomainAnchors.isStructuralHit("src/Service.java", "message.info('非前端文件')", false));
    }

    @Test
    void extractsMixedEnglishChineseDomainPhrasesAndFiltersNoise() {
        List<String> terms =
            ChineseDomainAnchors.extract("修复 PDF导出 乱码与 mail模板 转换逻辑，排查 CRM商机 同步以及 TypeScript报错 和 fix模板", 8).stream()
                .map(ChineseDomainAnchors.DomainTerm::text).toList();
        assertTrue(terms.contains("PDF导出"), terms.toString());
        assertTrue(terms.contains("mail模板"), terms.toString());
        assertTrue(terms.contains("CRM商机"), terms.toString());
        assertFalse(terms.contains("TypeScript报错"), "停用词前缀/后缀不得生成混合短语: " + terms);
        assertFalse(terms.contains("fix模板"), "英文通用动词前缀不得生成混合短语: " + terms);
    }
}
