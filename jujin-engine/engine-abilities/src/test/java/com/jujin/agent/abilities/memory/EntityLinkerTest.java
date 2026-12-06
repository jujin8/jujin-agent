package com.jujin.agent.abilities.memory;

import com.jujin.agent.assess.memory.EntityLinker;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 实体链接：**唯一提法才补代码，通用后缀一律不补**。
 *
 * <p>这组用例的重点不是"能认出茅台"，而是"认不出银行/集团/时代时**不要乱认**"——
 * 记忆检索里补错一个代码，比少补一次更难发现。
 */
class EntityLinkerTest {

    private static final List<EntityLinker.Stock> STOCKS = List.of(
        new EntityLinker.Stock("600519", "贵州茅台"),
        new EntityLinker.Stock("600036", "招商银行"),
        new EntityLinker.Stock("601398", "工商银行"),
        new EntityLinker.Stock("000333", "美的集团"),
        new EntityLinker.Stock("600221", "海航集团"),
        new EntityLinker.Stock("300750", "宁德时代"),
        new EntityLinker.Stock("688187", "时代电气"),
        new EntityLinker.Stock("601318", "中国平安"),
        new EntityLinker.Stock("000001", "平安银行")
    );

    private static final EntityLinker LINKER = EntityLinker.of(STOCKS);

    @Test
    void uniqueShortNameIsLinked() {
        assertTrue(LINKER.expand("茅台还在吗").contains("600519"));
        assertTrue(LINKER.expand("宁德怎么样").contains("300750"), "前缀简称也要认");
    }

    /** 通用后缀 / 多家命中：宁可不补，也不要补错。 */
    @Test
    void ambiguousOrGenericMentionsAreNotLinked() {
        assertFalse(LINKER.expand("银行股怎么看").contains("600036"), "银行有多家");
        assertFalse(LINKER.expand("这个集团靠谱吗").contains("000333"), "集团有多家");
        assertFalse(LINKER.expand("时代变了吗").contains("300750"), "时代有宁德时代/时代电气");
        assertFalse(LINKER.expand("平安那边怎么样").contains("601318"), "平安有中国平安/平安银行");
    }

    /** 全称永远优先：短提法有歧义也不影响全称命中。 */
    @Test
    void fullNameWinsOverAmbiguity() {
        assertTrue(LINKER.expand("中国平安怎么样").contains("601318"));
        assertTrue(LINKER.expand("贵州茅台").contains("600519"));
    }

    /** 反向：用户说代码时补名称（记忆里可能只写了名称）。 */
    @Test
    void codeIsExpandedToName() {
        assertTrue(LINKER.expand("600519 还在吗").contains("贵州茅台"));
    }

    /** 不重复追加：已经写了全称和代码的查询保持原样。 */
    @Test
    void doesNotDuplicateWhatIsAlreadyThere() {
        String expanded = LINKER.expand("贵州茅台 600519");
        assertEquals(1, count(expanded, "600519"), expanded);
        assertEquals(1, count(expanded, "贵州茅台"), expanded);
    }

    /** 种子表兜底时，通用词仍然不能补 —— 种子里"银行"恰好只有招商银行，最容易误伤。 */
    @Test
    void seedUniverseStillBlocksGenericSuffixes() {
        var seeds = EntityLinker.from(null);
        assertEquals("银行", seeds.expand("银行"));
        assertEquals("集团", seeds.expand("集团"));
        assertEquals("时代", seeds.expand("时代"));
        assertTrue(seeds.expand("茅台").contains("600519"));
    }

    @Test
    void emptyUniverseIsIdentity() {
        assertEquals("茅台还在吗", EntityLinker.of(List.of()).expand("茅台还在吗"));
    }

    private static int count(String text, String token) {
        int n = 0;
        for (int i = 0; i + token.length() <= text.length(); i++) {
            if (text.startsWith(token, i)) n++;
        }
        return n;
    }
}
