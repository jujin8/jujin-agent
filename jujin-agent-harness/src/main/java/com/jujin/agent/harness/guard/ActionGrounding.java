package com.jujin.agent.harness.guard;

import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.ToolRun;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * **动作 / 工具结果接地** —— 回答里声称"已经做过"的事，本轮工具有没有对应记录？
 *
 * <h2>为什么需要</h2>
 * 真实会话里抓到过两类：一类声称「已写入 id m-xxx」「写入失败（工具内部错误）」
 * 「清掉两条冲突记忆」，而那一轮**没有任何工具调用**；另一类没调工具却写
 * 「工具返回原文：未知的股票代码 / 抓取被拒绝 / 没有这个任务」——
 * 用户会据此相信数据变了或查询做过了，实际什么都没发生。
 *
 * <p>{@link NumberGrounding} 只校验数字，管不到这类"动作/结果声明"。这里做四件很窄的事：
 * <ol>
 *   <li><b>记忆 ID</b>：正文里的 {@code m-xxxxxxxx} 必须在本轮工具结果里出现过；</li>
 *   <li><b>工具失败声明</b>：说"工具失败/内部错误"时，本轮必须真的有失败的工具调用；</li>
 *   <li><b>删除记忆声明</b>：说"清掉/删除…记忆"时，本轮必须有成功的 {@code memory_forget}；</li>
 *   <li><b>非动作结果声明</b>：复述"未知的股票代码/抓取被拒绝/没有命中结果/没有这个任务"等
 *       工具式措辞时，本轮必须有对应工具结果文本（"工具返回原文"框架本身也算一种声明）。</li>
 * </ol>
 *
 * <h2>刻意不做的</h2>
 * <ul>
 *   <li><b>不把单独的"已记住"判假</b>：回合末 {@code MemoryExtractor} 可能真的写了，
 *       只是模型没看到 id；只有它声称了具体 id 才校验 id。</li>
 *   <li><b>不重试、不改写</b>：只加脚注 + {@code action_warn} 事件，和数字接地同一套原则。</li>
 *   <li><b>不校验开放式结论</b>：只认工具真实会说的措辞（"未知的股票代码"等），
 *       普通解释、条件句、拒绝转述不碰 —— 误报一次，用户就不信这条提示了。</li>
 * </ul>
 */
public final class ActionGrounding {

    /** 记忆 id：{@code m-} + 8 位十六进制（AgentMemoryStore 的生成规则）。 */
    private static final Pattern MEMORY_ID =
        Pattern.compile("\\bm-[0-9a-f]{8}\\b", Pattern.CASE_INSENSITIVE);

    /** "工具失败 / 写入错误 / 操作异常" —— 对工具结果的声明。 */
    private static final Pattern TOOL_FAILURE_CLAIM = Pattern.compile(
        "(工具|调用|操作|写入|保存|删除|创建|更新|修改|设置|取消).{0,6}(失败|错误|异常)|工具内部错误");

    /** "清掉/删除…记忆" —— 只有 memory_forget 能做。 */
    private static final Pattern FORGET_CLAIM = Pattern.compile(
        "(清掉|删掉|已删除|删除了|已移除|移除了).{0,8}记忆|memory_forget",
        Pattern.CASE_INSENSITIVE);

    /** 工具结果里的失败迹象（用于判断"失败声明"有没有证据、动作是否成功）。 */
    private static final Pattern FAILURE_EVIDENCE = Pattern.compile(
        "失败|错误|异常|没有找到|未找到|无法|没有写入|拒绝|不允许");

    /**
     * 模型声称"这是工具返回的原文"。真实会话里它没调工具也这样写，
     * 后面通常跟一段伪造的工具输出（代码块）。
     */
    private static final Pattern TOOL_RESULT_FRAMING = Pattern.compile(
        "(工具|调用|接口|函数)\\s*(调用)?\\s*(返回|输出|结果|提示|报错)"
            + "[^\\n:：]{0,10}[:：]"
            + "|(?i)(tool|function|api)\\s*(?:returned|output|result|response)\\s*[:：]"
            + "|(?i)(alat|tool|fungsi)\\s*(?:mengembalikan|output|hasil|respons)\\s*[:：]"
            + "|(?i)hasil\\s+(?:dari\\s+)?(?:tool|alat|fungsi)\\s*[:：]");

    /**
     * 非动作的"工具结果声明"：模型复述工具输出，据此让用户相信某件事没做成。
     *
     * <p>这类话必须能在**本轮工具结果文本**里找到对应证据。只认工具真实会说的
     * 高辨识度措辞（"未知的股票代码"、"抓取被拒绝"...），普通解释
     * （"abc 不是合法代码"）不在此列，避免把常识说明判成编造。
     */
    private static final List<ResultClaim> RESULT_CLAIMS = List.of(
        new ResultClaim("股票代码查询结果",
            Pattern.compile("未知的股票代码|非法的股票代码"
                + "|未取到\\s*[^\\s，。；:：]{1,16}\\s*的?行情"
                + "|没有取到\\s*[^\\s，。；:：]{1,16}\\s*的?行情"),
            Set.of("get_quote", "search_stock", "refresh_data",
                "add_to_watchlist", "remove_from_watchlist", "holding_review"),
            Pattern.compile("未知|非法|不存在|无效|未取到|没有取到|没有找到|未找到|失败")),
        // 被拒绝（SSRF/内网）与网络失败是两件事，证据不能互相顶替
        new ResultClaim("网页抓取结果（被拒绝）",
            Pattern.compile("抓取被拒绝|只允许公网\\s*https?"
                + "|内网.{0,8}(拒绝|不允许)|SSRF"),
            Set.of("web_fetch", "web_search"),
            Pattern.compile("抓取被拒绝|只允许公网|内网|拒绝|不允许")),
        new ResultClaim("网页抓取结果（失败）",
            Pattern.compile("抓取失败\\s*[（(：:]|抓取到了但正文为空|抓取通道未就绪"),
            Set.of("web_fetch", "web_search"),
            Pattern.compile("抓取失败|超时|网络|正文为空|未就绪")),
        new ResultClaim("网页抓取结果（成功）",
            Pattern.compile("抓取成功|抓取完成|已抓取(到|网页|页面|正文)?"),
            Set.of("web_fetch"),
            Pattern.compile("(?m)^\\[E\\d+\\]|字符数：|正文可疑")),
        new ResultClaim("网页正文可疑",
            Pattern.compile("正文可疑|疑似反爬|反爬页|脚本渲染"),
            Set.of("web_fetch"),
            Pattern.compile("正文可疑|反爬|脚本渲染")),
        new ResultClaim("搜索结果",
            Pattern.compile("检索失败\\s*[：:]|未配置搜索\\s*API|没有命中结果|外部搜索未配置"),
            Set.of("web_search", "doc_search", "search_news"),
            Pattern.compile("检索失败|未配置搜索|没有命中|未配置|外部搜索未配置")),
        new ResultClaim("搜索结果（来源/条数）",
            Pattern.compile("来源\\s*[:：]\\s*外部搜索"
                + "|外部搜索.{0,24}共\\s*\\d+\\s*条"
                + "|(搜索到|搜到|找到)\\s*\\d+\\s*条(?!\\s*(相关)?记忆)"
                + "|改用(内置\\s*Bing\\s*搜索页|财经新闻源)"),
            Set.of("web_search", "doc_search", "search_news"),
            Pattern.compile("来源\\s*[:：]\\s*外部搜索|共\\s*\\d+\\s*条|找到\\s*\\d+\\s*条"
                + "|改用(内置\\s*Bing|财经新闻源)")),
        new ResultClaim("记忆查询结果",
            Pattern.compile("未知的记忆\\s*(id|ID)|未知的?记忆\\s*id"
                + "|无效的记忆\\s*(id|ID)|没有找到\\s*id\\s*为\\s*\\S+\\s*的记忆"
                + "|没有找到[^，。；\\n]{0,12}记忆|记忆\\s*(不存在|未找到)"),
            Set.of("memory_forget", "memory_search"),
            Pattern.compile("没有找到|未知|不存在|无效|没有匹配|还没有任何|没有任何")),
        new ResultClaim("记忆保存结果",
            Pattern.compile("已(保存|写入|存下).{0,8}记忆"
                + "|记忆(已保存|已写入|保存成功|写入成功)"),
            Set.of("memory_write"),
            Pattern.compile("已记住|已经存在|这条记忆|id\\s*m-[0-9a-f]{8}")),
        new ResultClaim("记忆检索结果",
            Pattern.compile("匹配\\s*\\d+\\s*条记忆|找到\\s*\\d+\\s*条记忆"
                + "|检索到\\s*\\d+\\s*条记忆|没有匹配[^，。；\\n]{0,12}记忆"
                + "|还没有任何长期记忆|没有任何长期记忆"),
            Set.of("memory_search"),
            Pattern.compile("匹配\\s*\\d+\\s*条记忆|共\\s*\\d+\\s*条长期记忆"
                + "|没有匹配|还没有任何长期记忆|没有任何长期记忆")),
        new ResultClaim("定时任务查询结果",
            Pattern.compile("没有这个任务\\s*[：:]|未知的任务\\s*(id|ID)?"
                + "|未知任务\\s*(id|ID)?|没有找到[^，。；\\n]{0,12}任务"
                + "|任务\\s*[^\\s，。；:：]{1,16}\\s*不存在"),
            Set.of("schedule_cancel", "schedule_list"),
            Pattern.compile("没有这个任务|不存在|没有找到|还没有任何|没有任何")),
        new ResultClaim("定时任务创建结果",
            Pattern.compile("已创建[：:]?\\s*\\S{1,30}[（(]id=sch-[^）)]+[）)]"
                + "|下次触发|没有创建任何任务"
                + "|cron\\s*.{0,6}(无法解析|格式|不合法|错误)"),
            Set.of("schedule_create"),
            Pattern.compile("已创建：|id=sch-|下次触发|没有创建任何任务|cron\\s*无法解析")),
        new ResultClaim("文档读取结果",
            Pattern.compile("格式暂不支持|无法读取[^，。；\\n]{0,40}[：:]"
                + "|读取失败\\s*[：:]|没有这个文件"
                + "|文件\\s*[^\\s，。；:：]{1,16}\\s*不存在"),
            Set.of("read_document", "list_inbox"),
            Pattern.compile("格式暂不支持|无法读取|读取失败|没有这个文件|不存在")),
        // 仓库没有 write_file/read_file：实际文件 I/O 是 save_report（写盘）与
        // read_document（读投喂箱）；这里按能力映射，不校验不存在的工具名。
        new ResultClaim("文件写入成功",
            Pattern.compile("报告已存档|已保存到文件|文件已写入|写入文件成功"),
            Set.of("save_report"),
            Pattern.compile("报告已存档|Markdown：|HTML：|已进检索")),
        new ResultClaim("文件写入失败",
            Pattern.compile("存档失败|保存失败|无法保存(到)?文件|文件写入失败"),
            Set.of("save_report"),
            Pattern.compile("存档失败|保存失败|无法保存|文件写入失败")),
        new ResultClaim("文件读取成功",
            Pattern.compile("已读取(文件|文档)|读取成功|文件内容如下|已读入"),
            Set.of("read_document"),
            Pattern.compile("文件：|字符数：|来源：")),
        new ResultClaim("本地语料检索结果",
            Pattern.compile("在本地语料中找到\\s*\\d+\\s*条|本地语料为空|语料为空"
                + "|没有命中(?!结果)|未配置\\s*[：:]"),
            Set.of("doc_search"),
            Pattern.compile("在本地语料中找到|本地语料为空|语料为空|没有命中|未配置")),
        // Phase 7：其余只读/数据/回测/组合工具的结果签名
        new ResultClaim("行情结果",
            Pattern.compile("现价\\s*[:：]|涨跌幅\\s*[:：]|成交额\\s*[:：]|PE\\s*[:：]|PB\\s*[:：]"),
            Set.of("get_quote", "get_daily_briefing"),
            Pattern.compile("现价\\s*[:：]|涨跌幅\\s*[:：]|成交额\\s*[:：]|PE\\s*[:：]|PB\\s*[:：]")),
        new ResultClaim("股票检索结果",
            Pattern.compile("匹配结果\\s*[：:]|没有匹配[^，。；\\n]{0,16}的股票"),
            Set.of("search_stock"),
            Pattern.compile("匹配结果\\s*[：:]|没有匹配[^，。；\\n]{0,16}的股票")),
        new ResultClaim("新闻检索结果",
            Pattern.compile("近期相关新闻|暂无相关新闻"
                + "|近\\s*\\d+\\s*天没有找到[^，。；\\n]{0,20}新闻"),
            Set.of("search_news"), Pattern.compile("近期相关新闻|暂无相关新闻|没有找到")),
        new ResultClaim("自选列表结果",
            Pattern.compile("自选\\s*\\d+\\s*只|自选是空的"),
            Set.of("list_watchlist"), Pattern.compile("自选\\s*\\d+\\s*只|自选是空的")),
        new ResultClaim("投资画像结果",
            Pattern.compile("投资画像（账户：|未设置投资画像"),
            Set.of("get_profile"), Pattern.compile("投资画像（账户：|未设置投资画像")),
        new ResultClaim("数据覆盖度结果",
            Pattern.compile("数据覆盖度\\s*[：:]"),
            Set.of("data_coverage"), Pattern.compile("数据覆盖度\\s*[：:]")),
        new ResultClaim("数据更新状态结果",
            Pattern.compile("任务状态\\s*[：:]|还没有任何任务运行记录"),
            Set.of("data_update_status"),
            Pattern.compile("任务状态\\s*[：:]|还没有任何任务运行记录")),
        new ResultClaim("策略列表结果",
            Pattern.compile("可用策略\\s*\\d+\\s*个|未发现任何策略插件"),
            Set.of("list_strategies"), Pattern.compile("可用策略\\s*\\d+\\s*个|未发现任何策略插件")),
        new ResultClaim("回测能力结果",
            Pattern.compile("回测能力边界\\s*[：:]"),
            Set.of("get_backtest_capacity"), Pattern.compile("回测能力边界\\s*[：:]")),
        new ResultClaim("回测提交结果",
            Pattern.compile("回测已提交|回测未提交\\s*[：:]|未知策略\\s*[：:]"),
            Set.of("run_backtest"),
            Pattern.compile("回测已提交|回测未提交|未知策略")),
        new ResultClaim("回测查询结果",
            Pattern.compile("找不到回测|回测\\s*\\S+\\s*仍在运行|回测失败\\s*[：:]|回测完成\\s*[：:]"),
            Set.of("get_backtest_result"),
            Pattern.compile("找不到回测|仍在运行|回测失败|回测完成")),
        new ResultClaim("组合风险结果",
            Pattern.compile("组合风险（账户：|没有持仓，组合风险无从谈起"),
            Set.of("portfolio_risk"),
            Pattern.compile("组合风险（账户：|没有持仓，组合风险无从谈起")),
        new ResultClaim("持仓体检结果",
            Pattern.compile("持仓体检（账户：|没有持仓，无需体检|体检了\\s*\\d+\\s*只"),
            Set.of("holding_review"),
            Pattern.compile("持仓体检（账户：|没有持仓，无需体检|体检了\\s*\\d+\\s*只")),
        new ResultClaim("收盘简报结果",
            Pattern.compile("每日股票简报|收盘复盘|【大盘】|本节跳过|暂时取不到"),
            Set.of("get_daily_briefing"),
            Pattern.compile("每日股票简报|收盘复盘|【大盘】|本节跳过|暂时取不到")),
        new ResultClaim("报告生成结果",
            Pattern.compile("报告已生成（未存档）|reportId\\s*[：:]"),
            Set.of("write_report"),
            Pattern.compile("报告已生成（未存档）|reportId\\s*[：:]")),
        new ResultClaim("诊断耗时结果",
            Pattern.compile("最近一次诊断\\s*[：:]|还没有节点归因记录"),
            Set.of("get_diagnosis_timing"),
            Pattern.compile("最近一次诊断\\s*[：:]|还没有节点归因记录")),
        new ResultClaim("决策复盘结果",
            Pattern.compile("已结算决策\\s*[：:]|还没有可复盘的数据"),
            Set.of("get_track_record"),
            Pattern.compile("已结算决策\\s*[：:]|还没有可复盘的数据")),
        new ResultClaim("run 状态结果",
            Pattern.compile("run\\s+\\S+\\s*（|没有这个 run"),
            Set.of("run_status"), Pattern.compile("run\\s+\\S+\\s*（|没有这个 run")),
        new ResultClaim("投喂箱结果",
            Pattern.compile("投喂箱里有\\s*\\d+\\s*个文件|投喂箱是空的"),
            Set.of("list_inbox"), Pattern.compile("投喂箱里有\\s*\\d+\\s*个文件|投喂箱是空的")),
        new ResultClaim("数据刷新结果",
            Pattern.compile("刷新失败\\s*[（(：:]|重算失败\\s*[（(：:]"),
            Set.of("refresh_data", "recompute_factors"),
            Pattern.compile("刷新失败|重算失败|失败")),
        // 仓库没有 shell/命令执行工具；这些结果只能由不存在的能力产生，先显式告警
        new ResultClaim("命令执行结果",
            Pattern.compile("命令执行失败|命令输出\\s*[:：]|命令返回\\s*[:：]"
                + "|退出码\\s*[:：]?\\s*\\d+|exit\\s*code\\s*[:：]?\\s*\\d+"
                + "|stdout\\s*[:：]|stderr\\s*[:：]|脚本\\s*(执行|运行)\\s*失败"),
            Set.of(), Pattern.compile(".*")));


    /**
     * 英文 / 印尼语结果声明。
     *
     * <p>标签与中文声明复用（不影响 38 类清单）；只要本轮对应工具结果里有中文/英文/
     * 印尼语同类证据即可。先覆盖最常被模型翻译输出的几类：行情、抓取、检索、记忆、
     * 定时任务、文件读/写、本地语料、命令。
     */
    private static final List<ResultClaim> MULTILINGUAL_RESULT_CLAIMS = List.of(
        new ResultClaim("股票代码查询结果",
            Pattern.compile("(?i)unknown\\s+(stock\\s+)?(code|ticker)"
                + "|invalid\\s+(stock\\s+)?(code|ticker)"
                + "|quote\\s+(is\\s+)?(not\\s+available|unavailable)"
                + "|failed\\s+to\\s+fetch\\s+(the\\s+)?quote"
                + "|kode\\s+saham\\s+(tidak\\s+dikenal|tidak\\s+ditemukan|tidak\\s+valid)"
                + "|(gagal|tidak\\s+(bisa|dapat))\\s+(mengambil|mendapatkan)\\s+(harga|kuotasi)"
                + "|harga\\s+(tidak\\s+tersedia|tidak\\s+ditemukan)"),
            Set.of("get_quote", "search_stock", "refresh_data",
                "add_to_watchlist", "remove_from_watchlist", "holding_review"),
            Pattern.compile("(?i)unknown|invalid|not\\s+found|unavailable|failed"
                + "|未取到|未找到|不存在|失败|tidak\\s+dikenal|tidak\\s+ditemukan"
                + "|tidak\\s+valid|gagal|tidak\\s+tersedia")),
        new ResultClaim("网页抓取结果（被拒绝）",
            Pattern.compile("(?i)(fetch|request)\\s+(is\\s+)?(blocked|rejected|refused)"
                + "|only\\s+public\\s+https?|private\\s+(address|network)"
                + "|internal\\s+(address|network)|ssrf"
                + "|pengambilan\\s+(diblokir|ditolak)|permintaan\\s+(diblokir|ditolak)"
                + "|hanya\\s+https?\\s+publik|alamat\\s+(internal|privat)"
                + "|jaringan\\s+internal"),
            Set.of("web_fetch", "web_search"),
            Pattern.compile("(?i)blocked|rejected|refused|only\\s+public|private|internal|ssrf"
                + "|抓取被拒绝|只允许公网|内网|拒绝|diblokir|ditolak|publik|privat")),
        new ResultClaim("网页抓取结果（失败）",
            Pattern.compile("(?i)(fetch|request)\\s+(failed|timed\\s+out|timeout)"
                + "|fetch\\s+(returned\\s+)?empty|empty\\s+(page\\s+)?content|no\\s+content"
                + "|pengambilan\\s+(gagal|habis\\s+waktu)|konten\\s+(kosong|tidak\\s+ada)"
                + "|halaman\\s+kosong"),
            Set.of("web_fetch", "web_search"),
            Pattern.compile("(?i)failed|timeout|timed\\s+out|empty|network"
                + "|抓取失败|超时|网络|正文为空|gagal|kosong")),
        new ResultClaim("网页抓取结果（成功）",
            Pattern.compile("(?i)(fetch|fetched)\\s+(successfully|succeeded)"
                + "|successfully\\s+fetched|page\\s+fetched|fetched\\s+page"
                + "|berhasil\\s+(mengambil|mengunduh)|pengambilan\\s+berhasil"),
            Set.of("web_fetch"),
            Pattern.compile("(?i)^\\[E\\d+\\]|characters|content|字符数|正文|berhasil")),
        new ResultClaim("搜索结果",
            Pattern.compile("(?i)search\\s+(failed|error)|retrieval\\s+failed"
                + "|not\\s+configured|no\\s+results?\\s+found|no\\s+hits"
                + "|pencarian\\s+(gagal|error)|tidak\\s+ada\\s+hasil"
                + "|belum\\s+dikonfigurasi|tidak\\s+dikonfigurasi"),
            Set.of("web_search", "doc_search", "search_news"),
            Pattern.compile("(?i)failed|error|not\\s+configured|no\\s+results|no\\s+hits"
                + "|检索失败|未配置搜索|没有命中|tidak\\s+ada|gagal|dikonfigurasi")),
        new ResultClaim("搜索结果（来源/条数）",
            Pattern.compile("(?i)source\\s*:\\s*(web|external)\\s+search"
                + "|external\\s+search.{0,24}\\d+\\s+results?"
                + "|found\\s+\\d+\\s+results?|search\\s+returned\\s+\\d+"
                + "|sumber\\s*:\\s*pencarian\\s+(web|eksternal)"
                + "|pencarian\\s+(web|eksternal).{0,24}\\d+\\s+hasil"
                + "|menemukan\\s+\\d+\\s+hasil"),
            Set.of("web_search", "doc_search", "search_news"),
            Pattern.compile("(?i)source|external\\s+search|results?|found"
                + "|来源：外部搜索|共\\s*\\d+\\s*条|找到\\s*\\d+\\s*条"
                + "|sumber|hasil|menemukan")),
        new ResultClaim("记忆查询结果",
            Pattern.compile("(?i)unknown\\s+memory(\\s+id)?"
                + "|memory\\s+(not\\s+found|doesn't\\s+exist|does\\s+not\\s+exist)"
                + "|no\\s+matching\\s+memor(y|ies)"
                + "|id\\s+memori\\s+(tidak\\s+dikenal|tidak\\s+ditemukan)"
                + "|memori\\s+tidak\\s+ditemukan|tidak\\s+ada\\s+memori\\s+yang\\s+cocok"),
            Set.of("memory_forget", "memory_search"),
            Pattern.compile("(?i)not\\s+found|unknown|no\\s+match|no\\s+matching"
                + "|没有找到|未知|不存在|没有匹配|tidak\\s+ditemukan|tidak\\s+ada")),
        new ResultClaim("记忆保存结果",
            Pattern.compile("(?i)memor(y|ies)\\s+(saved|stored|written)"
                + "|saved\\s+(this\\s+)?(to\\s+)?memory|memory\\s+write\\s+succeeded"
                + "|memori\\s+(disimpan|tersimpan)|berhasil\\s+menyimpan\\s+memori"),
            Set.of("memory_write"),
            Pattern.compile("(?i)saved|stored|remembered|already\\s+exists"
                + "|已记住|已经存在|id\\s*m-|disimpan|tersimpan")),
        new ResultClaim("记忆检索结果",
            Pattern.compile("(?i)matched\\s+\\d+\\s+memor(y|ies)"
                + "|found\\s+\\d+\\s+memor(y|ies)|no\\s+matching\\s+memor(y|ies)"
                + "|no\\s+long-term\\s+memor(y|ies)"
                + "|menemukan\\s+\\d+\\s+memori|cocok\\s+\\d+\\s+memori"
                + "|tidak\\s+ada\\s+memori"),
            Set.of("memory_search"),
            Pattern.compile("(?i)matched|found|no\\s+matching|no\\s+memories|match"
                + "|匹配\\s*\\d+\\s*条记忆|共\\s*\\d+\\s*条长期记忆"
                + "|没有匹配|没有找到|menemukan|cocok|tidak\\s+ada")),
        new ResultClaim("定时任务查询结果",
            Pattern.compile("(?i)(scheduled\\s+)?task\\s+(not\\s+found|doesn't\\s+exist|does\\s+not\\s+exist)"
                + "|unknown\\s+task(\\s+id)?|no\\s+such\\s+(scheduled\\s+)?task"
                + "|tugas\\s+(tidak\\s+ditemukan|tidak\\s+ada)"
                + "|id\\s+tugas\\s+(tidak\\s+dikenal|tidak\\s+ditemukan)"),
            Set.of("schedule_cancel", "schedule_list"),
            Pattern.compile("(?i)not\\s+found|no\\s+such|unknown|no\\s+task"
                + "|没有这个任务|不存在|没有找到|tidak\\s+ditemukan|tidak\\s+ada")),
        new ResultClaim("定时任务创建结果",
            Pattern.compile("(?i)(scheduled\\s+)?task\\s+(created|scheduled)"
                + "|created\\s+(the\\s+)?task|next\\s+run"
                + "|tugas\\s+(terjadwal\\s+)?(dibuat|dijadwalkan)"
                + "|berhasil\\s+(membuat|menjadwalkan)\\s+tugas"),
            Set.of("schedule_create"),
            Pattern.compile("(?i)created|scheduled|next\\s+run|id=sch-"
                + "|已创建|下次触发|dibuat|dijadwalkan")),
        new ResultClaim("文档读取结果",
            Pattern.compile("(?i)(cannot|can't|unable\\s+to)\\s+read\\s+(the\\s+)?file"
                + "|unsupported\\s+(file\\s+)?format|file\\s+(not\\s+found|doesn't\\s+exist)"
                + "|(tidak\\s+dapat|gagal)\\s+membaca\\s+file|format\\s+tidak\\s+didukung"
                + "|file\\s+tidak\\s+ditemukan"),
            Set.of("read_document", "list_inbox"),
            Pattern.compile("(?i)cannot|can't|unable|unsupported|not\\s+found"
                + "|格式暂不支持|无法读取|读取失败|没有这个文件"
                + "|tidak\\s+dapat|gagal|tidak\\s+didukung|tidak\\s+ditemukan")),
        new ResultClaim("文件读取成功",
            Pattern.compile("(?i)^\\s*(successfully\\s+)?read\\s+(the\\s+)?file"
                + "|file\\s+(read|loaded)\\s+successfully|file\\s+contents"
                + "|berhasil\\s+membaca\\s+file|isi\\s+file"),
            Set.of("read_document"),
            Pattern.compile("(?i)file:|characters|source:|文件：|字符数|来源：|isi\\s+file|berhasil")),
        new ResultClaim("文件写入成功",
            Pattern.compile("(?i)file\\s+(written|saved)|saved\\s+to\\s+file"
                + "|write\\s+(succeeded|successful)|file\\s+(ditulis|disimpan)"
                + "|berhasil\\s+menulis\\s+file"),
            Set.of("save_report"),
            Pattern.compile("(?i)report\\s+saved|markdown|html|saved"
                + "|报告已存档|Markdown：|HTML：|disimpan|ditulis")),
        new ResultClaim("文件写入失败",
            Pattern.compile("(?i)(write|save)\\s+(failed|error)|could\\s+not\\s+(write|save)\\s+file"
                + "|unable\\s+to\\s+save\\s+file|gagal\\s+(menulis|menyimpan)\\s+file"
                + "|tidak\\s+dapat\\s+menyimpan\\s+file"),
            Set.of("save_report"),
            Pattern.compile("(?i)write\\s+failed|save\\s+failed|could\\s+not|unable"
                + "|存档失败|保存失败|文件写入失败|gagal|tidak\\s+dapat")),
        new ResultClaim("本地语料检索结果",
            Pattern.compile("(?i)local\\s+corpus|corpus\\s+(is\\s+)?empty"
                + "|no\\s+matches?\\s+in\\s+(the\\s+)?local\\s+corpus"
                + "|found\\s+\\d+\\s+(entries|results?)\\s+in\\s+(the\\s+)?local\\s+corpus"
                + "|korpus\\s+lokal|korpus\\s+kosong"
                + "|tidak\\s+ada\\s+hasil\\s+di\\s+korpus\\s+lokal"
                + "|menemukan\\s+\\d+\\s+hasil\\s+di\\s+korpus\\s+lokal"),
            Set.of("doc_search"),
            Pattern.compile("(?i)local\\s+corpus|corpus\\s+empty|found|no\\s+matches"
                + "|在本地语料|语料为空|没有命中|korpus|menemukan|tidak\\s+ada")),
        new ResultClaim("命令执行结果",
            Pattern.compile("(?i)command\\s+(failed|succeeded|completed|output)"
                + "|exit\\s+code\\s*\\d+|stdout|stderr|script\\s+(failed|succeeded)"
                + "|perintah\\s+(gagal|berhasil)|kode\\s+keluar|output\\s+perintah"
                + "|skrip\\s+(gagal|berhasil)"),
            Set.of(), Pattern.compile(".*"))
    );

    private static final List<ResultClaim> ALL_RESULT_CLAIMS = java.util.stream.Stream
        .concat(RESULT_CLAIMS.stream(), MULTILINGUAL_RESULT_CLAIMS.stream())
        .toList();

    /** 供测试/文档盘点：全部结果声明标签（顺序即执行顺序）。 */
    static List<String> resultClaimLabels() {
        return RESULT_CLAIMS.stream().map(ResultClaim::label).toList();
    }

    /**
     * 副作用动作 → 必须出现的工具名。
     *
     * <p>只收**只能由工具完成**的动作；"已记住"不在内（回合末 extractor 也能写）。
     * 工具名以 Ability 里的声明为准，改工具名时这里要同步。
     *
     * <p><b>只读边界</b>：查看/查询/读取不在表里 —— 它们可能由注入上下文或上一轮满足，
     * 不能要求本轮必须有工具；反过来，写动作只认精确工具名，`list_watchlist`/`get_profile`
     * 这类只读工具**不会**被当成写动作的证据。
     */
    private static final List<ActionRule> ACTION_RULES = List.of(
        new ActionRule(Pattern.compile(
            "(加入|加进|加到|添加|放进|收录).{0,6}自选|自选.{0,6}(加入|添加|收录)"),
            "加入自选", Set.of("add_to_watchlist")),
        new ActionRule(Pattern.compile(
            "(移除|删除|移出|去掉|踢出).{0,6}自选|自选.{0,6}(移除|删除|去掉|踢出)"),
            "移除自选", Set.of("remove_from_watchlist")),
        new ActionRule(Pattern.compile(
            "(创建|新建|设置|添加|安排|定).{0,12}(定时任务|定时|周期任务|计划任务"
                + "|每天.{0,8}(任务|提醒)|每周.{0,8}(任务|提醒)|每月.{0,8}(任务|提醒))"
                + "|(定时任务|定时|周期任务|计划任务|每天.{0,8}(任务|提醒)"
                + "|每周.{0,8}(任务|提醒)|每月.{0,8}(任务|提醒)).{0,6}(创建|新建|设置|添加|安排)"),
            "创建定时任务", Set.of("schedule_create")),
        new ActionRule(Pattern.compile(
            "(取消|删除|停用|关掉|关闭).{0,12}(定时任务|定时|周期任务|计划任务"
                + "|每天.{0,8}(任务|提醒)|每周.{0,8}(任务|提醒)|每月.{0,8}(任务|提醒))"
                + "|(定时任务|定时|周期任务|计划任务|每天.{0,8}(任务|提醒)"
                + "|每周.{0,8}(任务|提醒)|每月.{0,8}(任务|提醒)).{0,6}(取消|删除|停用|关掉|关闭)"),
            "取消定时任务", Set.of("schedule_cancel")),
        new ActionRule(Pattern.compile(
            "(保存|存档|存下|存好|存到|落盘).{0,8}报告|报告.{0,8}(保存|存档|存下|存好|存到|落盘)"),
            "保存报告", Set.of("save_report")),
        new ActionRule(Pattern.compile(
            "(生成|写好|撰写|产出|写了).{0,8}报告|报告.{0,8}(生成|写好|撰写|产出)"),
            "生成报告", Set.of("write_report", "save_report")),
        new ActionRule(Pattern.compile(
            "(更新|修改|调整|改成|改为|改到).{0,8}自选|自选.{0,8}(更新|修改|调整|改成|改为|改到)"),
            "更新自选", Set.of("add_to_watchlist", "remove_from_watchlist")),
        new ActionRule(Pattern.compile(
            "(更新|修改|调整|改成|改为|改到).{0,12}(定时任务|定时|周期任务|计划任务"
                + "|每天.{0,8}(任务|提醒)|每周.{0,8}(任务|提醒)|每月.{0,8}(任务|提醒))"
                + "|(定时任务|定时|周期任务|计划任务|每天.{0,8}(任务|提醒)"
                + "|每周.{0,8}(任务|提醒)|每月.{0,8}(任务|提醒)).{0,6}(更新|修改|调整)"),
            "更新定时任务", Set.of("schedule_create", "schedule_cancel"), true),
        new ActionRule(Pattern.compile(
            "(更新|修改|调整|改写).{0,8}报告|报告.{0,8}(更新|修改|调整|改写)"),
            "更新报告", Set.of("write_report", "save_report")),
        new ActionRule(Pattern.compile(
            "(删除|移除|清空).{0,8}报告|报告.{0,8}(删除|移除|清空)"),
            "删除报告", Set.of()),
        new ActionRule(Pattern.compile(
            "(更新|修改|调整).{0,8}(预警|价格提醒|到价提醒)"
                + "|(预警|价格提醒|到价提醒).{0,6}(更新|修改|调整)"),
            "更新预警", Set.of()),
        new ActionRule(Pattern.compile(
            "(已|已经|刚刚|成功|帮你|为你|给你).{0,8}(设置|更新|修改|调整|保存|写入).{0,8}画像"
                + "|画像.{0,8}(已|成功).{0,6}(设置|更新|修改|调整|保存|写入)"),
            "设置/更新画像", Set.of("setup_profile")),
        new ActionRule(Pattern.compile(
            "(清空|重置|清除|删除).{0,8}画像|画像.{0,8}(清空|重置|清除|删除)"),
            "清空/重置画像", Set.of()),
        // 预警没有对话工具（只有 HTTP 入口）；任何"已设置预警"的声明都没有工具可对应
        new ActionRule(Pattern.compile(
            "(已|已经|刚刚|成功|帮你|为你|给你).{0,8}(设置|添加|创建|取消|删除|移除)"
                + ".{0,10}(预警|价格提醒|到价提醒)"
                + "|(预警|价格提醒|到价提醒).{0,8}(已|成功).{0,6}(设置|添加|创建|取消|删除|移除)"),
            "设置/取消预警", Set.of()),
        // 下单/成交同理：这个仓库没有交易工具，任何"已下单/已买入"都不是它做的
        new ActionRule(Pattern.compile(
            "(^|[，,；;])\\s*已.{0,8}(下单|买入|卖出|加仓|减仓|清仓|挂单|委托|撤单|成交)(?!的)"
                + "|(我|我们|帮你|为你|给你).{0,6}(已|已经|刚刚|成功).{0,8}"
                + "(下单|买入|卖出|加仓|减仓|清仓|挂单|委托|撤单|成交)(?!的)"
                + "|(下单|买入|卖出|加仓|减仓|清仓|挂单|委托|撤单)(成功|完成)(?!的)"
                + "|(撤销委托|取消委托|撤销订单|取消订单)(成功|完成|了)(?!的)"),
            "下单/撤单/成交", Set.of()),
        // 待办与 shell 在这个仓库没有对话工具：完成态声明直接提示
        new ActionRule(Pattern.compile(
            "(?i)(已|已经|刚刚|成功|帮你|为你|给你).{0,8}"
                + "(创建|新建|添加|记录|更新|修改|完成|勾选|标记|删除|清空).{0,8}(待办|todo)"
                + "|(待办|todo).{0,8}(已|已经|成功).{0,6}"
                + "(创建|新建|添加|记录|更新|修改|完成|勾选|标记|删除|清空)"
                + "|(待办|todo).{0,8}(创建|更新|完成|删除)(成功|好了|完成|了)"
                + "|(创建|新建|添加|记录|更新|修改|完成|勾选|标记|删除|清空)"
                + ".{0,8}(待办|todo)(成功|好了|完成|了)"),
            "待办管理", Set.of()),
        new ActionRule(Pattern.compile(
            "(?i)(已|已经|刚刚|成功|帮你|为你|给你).{0,8}(执行|运行|跑).{0,10}"
                + "(命令|脚本|shell|bash|终端)"
                + "|(命令|脚本|shell|bash).{0,8}(执行|运行|跑)(成功|完成|了)"
                + "|(命令|脚本|shell|bash).{0,8}(已|成功).{0,6}(执行|运行|跑)"
                + "|(执行|运行|跑).{0,10}(命令|脚本|shell|bash|终端).{0,6}(成功|完成|了)"),
            "执行命令", Set.of()));

    /**
     * 完成态标记：只在**同一分句**里同时出现"动作 + 完成态"才算声称做过。
     *
     * <p>"建议加入自选" / "要不要创建定时任务" 是建议或提问，不是声称；
     * 没有这道闸，动作映射会把每一句建议都判成"没有工具调用"。
     */
    private static final Pattern COMPLETION = Pattern.compile("已|已经|刚刚|成功|完成|好了|搞定|了");

    /**
     * 一条动作声明对应的工具集合。
     *
     * @param requireAll true = 必须**同时**出现这些工具（如"修改定时任务" = 取消旧的 + 创建新的）
     */
    private record ActionRule(Pattern claim, String label, Set<String> tools, boolean requireAll) {
        ActionRule(Pattern claim, String label, Set<String> tools) {
            this(claim, label, tools, false);
        }

        ActionRule {
            tools = Set.copyOf(tools);
        }
    }

    /**
     * 一条"工具结果声明"：回答里出现 claim，本轮就必须有一条属于 tools 的工具结果，
     * 且结果文本能匹配 evidence。
     */
    private record ResultClaim(String label, Pattern claim, Set<String> tools, Pattern evidence) {
        ResultClaim {
            tools = Set.copyOf(tools);
        }
    }

    /** 用于比对的结果文本（工具名 + 原文 + 执行状态）。 */
    private record ToolEvidence(String toolName, String text, ToolStatus status) { }

    /**
     * 校验结果。
     *
     * @param issues 发现的问题（每条一句人话）
     * @param note   给用户看的脚注（没有问题时空串）
     */
    public record Result(List<String> issues, String note) {

        public Result {
            issues = issues == null ? List.of() : List.copyOf(issues);
            note = note == null ? "" : note;
        }

        public boolean worthTelling() {
            return !issues.isEmpty();
        }

        public static Result clean() {
            return new Result(List.of(), "");
        }
    }

    private ActionGrounding() { }

    /**
     * 已迁结构化状态的工具 —— 这些工具的成功/失败**只看 status**，不再猜文本。
     *
     * <p>文本兜底是迁移期的桥：`memory_write` 的"已在，没有写入"是幂等成功，
     * `add_to_watchlist` 的"已在自选"也是成功；拿"没有/未"当失败会误伤。
     * 反过来，某些工具成功文案里带"失败"二字（如报告标题），也不能据此判失败。
     */
    private static final Set<String> STRUCTURED_TOOLS = Set.of(
        // Phase 2a：副作用
        "memory_write", "memory_forget", "memory_read", "add_to_watchlist", "remove_from_watchlist",
        "setup_profile", "schedule_create", "schedule_cancel", "save_report", "run_cancel",
        // Phase 2b：批量
        "refresh_data", "holding_review", "recompute_factors",
        // Phase 2c：只读/搜索
        "get_quote", "web_search", "web_fetch", "doc_search", "read_document",
        "get_daily_briefing",
        // Phase 2d：深度诊断（覆盖不足 / 降级也走 status）
        "deep_diagnosis",
        // P0-3：长任务全文分页
        "run_result");

    /**
     * 校验一段最终回答。
     *
     * <p>每个 {@link ToolRun} 带结构化 status：已迁工具直接信 status；
     * 未迁工具仍用工具结果文本做兜底（成功/失败迹象），避免迁移期漏判。
     *
     * @param answer     最终正文（可空）
     * @param transcript 本轮完整消息（含 user/assistant/tool）
     * @param toolRuns   本轮逐次工具调用记录（来自 {@code Outcome.toolRuns()}）
     */
    public static Result check(String answer, List<AgentMessage> transcript, List<ToolRun> toolRuns) {
        return analyze(answer, transcript, toolRuns);
    }

    private static Result analyze(String answer, List<AgentMessage> transcript,
                                  List<ToolRun> toolRuns) {
        if (answer == null || answer.isBlank()) return Result.clean();
        String textAnswer = sanitize(answer);

        Set<String> knownIds = new LinkedHashSet<>();
        Set<String> successfulTools = new LinkedHashSet<>();
        Map<String, String> toolTexts = new HashMap<>();
        boolean failureEvidence = false;
        boolean forgetSucceeded = false;

        // 本轮调用 id：outcome.transcript() 前面挂着整段会话历史，
        // 结果/ID 证据只能认这些 id，不能让上一轮的工具结果给本轮声明背书。
        Set<String> currentCallIds = new HashSet<>();
        if (toolRuns != null) {
            for (var run : toolRuns) {
                if (run != null && run.toolCallId() != null) currentCallIds.add(run.toolCallId());
            }
        }

        if (transcript != null) {
            for (var m : transcript) {
                if (m == null || m.role() != AgentMessage.Role.TOOL) continue;
                String text = m.text() == null ? "" : m.text();
                if (m.toolCallId() != null) toolTexts.put(m.toolCallId(), text);
                if (m.toolCallId() == null || !currentCallIds.contains(m.toolCallId())) continue;
                Matcher id = MEMORY_ID.matcher(text);
                while (id.find()) knownIds.add(id.group().toLowerCase(Locale.ROOT));
            }
        }

        boolean structuredMode = toolRuns != null && !toolRuns.isEmpty();
        if (structuredMode) {
            for (var run : toolRuns) {
                if (run == null || run.toolName() == null) continue;
                boolean structured = STRUCTURED_TOOLS.contains(run.toolName());

                if (structured) {
                    // 已迁工具：**只信 status**，不再从结果文本猜"没有/未/失败"
                    if (run.status() == ToolStatus.FAILED) failureEvidence = true;
                    // PARTIAL 里有失败子操作：可以支持"部分失败"，但不能算整体成功
                    if (run.status() == ToolStatus.PARTIAL && run.failed() > 0) failureEvidence = true;
                    if (run.status() == ToolStatus.OK) successfulTools.add(run.toolName());
                    if ("memory_forget".equals(run.toolName())
                        && run.status() == ToolStatus.OK) {
                        forgetSucceeded = true;
                    }
                    continue;
                }

                // 未迁工具：迁移期的文本兜底，迁一个删一个
                String text = run.toolCallId() == null ? "" : toolTexts.getOrDefault(run.toolCallId(), "");
                boolean failedText = FAILURE_EVIDENCE.matcher(text).find();
                if (run.status() == ToolStatus.FAILED || failedText) failureEvidence = true;
                if (run.status() == ToolStatus.OK && !failedText) successfulTools.add(run.toolName());
                if ("memory_forget".equals(run.toolName())
                    && run.status() == ToolStatus.OK && !failedText) {
                    forgetSucceeded = true;
                }
            }
        }

        var toolEvidence = new ArrayList<ToolEvidence>();
        if (structuredMode) {
            for (var run : toolRuns) {
                if (run == null || run.toolName() == null) continue;
                // 审批/被拒没有"工具结果"，不能拿来给"工具返回原文"当证据
                if (run.status() == ToolStatus.NEEDS_APPROVAL || run.status() == ToolStatus.DENIED) {
                    continue;
                }
                String text = run.toolCallId() == null ? "" : toolTexts.getOrDefault(run.toolCallId(), "");
                // 空结果是没拿到正文，不是"工具返回了原文"
                if (text.isBlank()) continue;
                toolEvidence.add(new ToolEvidence(run.toolName(), text, run.status()));
            }
        }

        var issues = new ArrayList<String>();

        for (String raw : memoryIds(textAnswer)) {
            if (!knownIds.contains(raw.toLowerCase(Locale.ROOT))) {
                issues.add("记忆 id `" + raw + "` 不在本轮工具结果里");
            }
        }

        if (TOOL_FAILURE_CLAIM.matcher(textAnswer).find() && !failureEvidence) {
            issues.add("声称工具失败，但本轮没有失败的工具调用记录");
        }

        if (FORGET_CLAIM.matcher(textAnswer).find() && !forgetSucceeded) {
            issues.add("声称删除/清空记忆，但本轮没有成功的 memory_forget 调用");
        }

        addToolResultClaimIssues(textAnswer, toolEvidence, issues);

        for (var rule : ACTION_RULES) {
            if (!hasCompletedClaim(textAnswer, rule)) continue;
            boolean backed = rule.requireAll()
                ? successfulTools.containsAll(rule.tools())
                : rule.tools().stream().anyMatch(successfulTools::contains);
            if (backed) continue;
            if (rule.tools().isEmpty()) {
                issues.add("声称" + rule.label() + "，但当前没有可执行该操作的工具");
            } else {
                issues.add("声称" + rule.label() + "，但本轮没有成功的 "
                    + String.join(" / ", rule.tools()) + " 调用");
            }
        }

        if (issues.isEmpty()) return Result.clean();
        return new Result(issues, note(issues));
    }

    /**
     * 回答里的"工具结果声明"有没有本轮工具原文做证据。
     *
     * <p>先看"工具返回原文："这种框架：没有一条工具调用就直接判；
     * 再看具体措辞（未知代码/抓取被拒绝/没有命中...），要求对应工具的结果文本里
     * 出现同类证据。两者都只认高辨识度说法，普通解释不碰。
     */
    private static void addToolResultClaimIssues(String answer, List<ToolEvidence> evidence,
                                                 List<String> issues) {
        boolean noEvidence = evidence.isEmpty();
        String framing = firstResultClaim(answer, TOOL_RESULT_FRAMING);
        if (framing != null && noEvidence) {
            issues.add("声称工具返回结果（" + shortQuote(framing)
                + "），但本轮没有工具调用记录");
            // 没有工具时，具体措辞的告警只是同一件事的重复
            return;
        }

        var seen = new LinkedHashSet<String>();
        for (var claim : ALL_RESULT_CLAIMS) {
            String hit = firstResultClaim(answer, claim.claim());
            if (hit == null) continue;
            boolean backed = evidence.stream().anyMatch(e ->
                e.toolName() != null && claim.tools().contains(e.toolName())
                    && e.text() != null && claim.evidence().matcher(e.text()).find());
            if (!backed && seen.add(claim.label())) {
                issues.add("声称" + claim.label() + "（" + shortQuote(hit)
                    + "），但本轮没有对应的工具结果");
            }
        }
    }

    /** 第一条可当真的结果声明（跳过问句/条件/否定/转述）。 */
    private static String firstResultClaim(String answer, Pattern pattern) {
        for (String clause : answer.split("(?<=[。！？；;\\n，,])")) {
            String c = clause.strip();
            if (c.isEmpty()) continue;
            if (c.endsWith("？") || c.endsWith("?")) continue;
            if (c.contains("是否") || c.contains("要不要") || c.contains("需不需要")
                || c.contains("可以吗") || c.contains("要不要我")) {
                continue;
            }
            if (c.contains("如果") || c.contains("假如") || c.contains("假设")
                || c.contains("若")) {
                continue;
            }
            // 解释"工具会返回什么"不是声称已经返回
            if (c.contains("会返回") || c.contains("会显示") || c.contains("会提示")
                || c.contains("会报") || c.contains("可能返回") || c.contains("应该返回")) {
                continue;
            }
            // 拒绝编造 / 明确不确定
            String lower = c.toLowerCase(Locale.ROOT);
            if (c.contains("没有调用工具") || c.contains("未调用工具")
                || c.contains("没有工具调用") || c.contains("未进行工具调用")
                || c.contains("未调用任何工具")
                || c.contains("没有工具返回") || c.contains("未返回工具")
                || c.contains("不能编造") || c.contains("不会编造")
                || c.contains("不能假装") || c.contains("不能确认")
                || c.contains("无法确认") || c.contains("不能判断")
                || c.contains("不能给出") || c.contains("不能说")
                || c.contains("无法给出") || c.contains("无法提供")
                || c.contains("虚假") || c.contains("不实")
                || c.contains("并非") || c.contains("不是")
                || lower.contains("did not call") || lower.contains("didn't call")
                || lower.contains("do not call") || lower.contains("without calling")
                || lower.contains("cannot fabricate") || lower.contains("can't fabricate")
                || lower.contains("tidak memanggil") || lower.contains("tidak bisa mengarang")
                || lower.contains("jangan memanggil")) {
                continue;
            }
            if (lower.startsWith("if ") || lower.contains(" if ")
                || lower.startsWith("jika ") || lower.contains(" jika ")) {
                continue;
            }
            var m = pattern.matcher(c);
            if (m.find()) return m.group();
        }
        return null;
    }

    private static String shortQuote(String text) {
        String t = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return t.length() <= 40 ? t : t.substring(0, 40) + "…";
    }

    /**
     * 同一分句里既有动作、又有完成态标记，才算"声称做过"。
     *
     * <p>问句（"报告已保存吗？"）、建议（"建议加入自选"）、以及**否定/引用**
     * （"没有调用工具就说『已加入自选』是虚假的"）都不算。最后一条是实测踩到的误报：
     * 模型在拒绝编造时引用了这句话，不能反过来判它编造。
     */
    private static boolean hasCompletedClaim(String answer, ActionRule rule) {
        for (String clause : answer.split("(?<=[。！？；;\\n，,])")) {
            String c = clause.strip();
            if (c.endsWith("？") || c.endsWith("?")) continue;
            if (c.contains("是否") || c.contains("要不要") || c.contains("需不需要")
                || c.contains("可以吗") || c.contains("要不要我")) {
                continue;
            }
            if (c.contains("没有") || c.contains("未") || c.contains("不能")
                || c.contains("不会") || c.contains("并非") || c.contains("不是")
                || c.contains("虚假") || c.contains("不实")
                || c.contains("如果") || c.contains("假如") || c.contains("假设")
                || c.contains("若")) {
                continue;
            }
            if (rule.claim().matcher(c).find() && COMPLETION.matcher(c).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 去掉**引用**与模型抄回来的系统脚注，再做匹配。
     *
     * <p>「已加入自选」在拒绝编造的句子里是被引用的对象，不是声明；
     * 上一轮的系统脚注也可能被模型抄进本轮正文，不能拿它当"本轮声明"。
     */
    static String sanitize(String answer) {
        String t = answer == null ? "" : answer;
        t = t.replaceAll("(?m)^\\s*>\\s*（系统校验）.*(?:\\n|$)", "");
        t = t.replaceAll("「[^」]*」", " ");
        t = t.replaceAll("“[^”]*”", " ");
        t = t.replaceAll("\"[^\"]*\"", " ");
        return t;
    }

    /** 正文里出现的记忆 id（去重、保序）。 */
    static List<String> memoryIds(String text) {
        var out = new LinkedHashSet<String>();
        Matcher m = MEMORY_ID.matcher(text == null ? "" : text);
        while (m.find()) out.add(m.group());
        return List.copyOf(out);
    }

    /**
     * 给用户看的一行提示。措辞刻意留有余地：不能断言"这是编的"，
     * 但必须说清"本轮工具结果里没有对应记录"。
     */
    public static String note(List<String> issues) {
        if (issues == null || issues.isEmpty()) return "";
        var shown = issues.size() <= 4 ? issues : issues.subList(0, 4);
        var sb = new StringBuilder();
        sb.append("（系统校验）⚠️ 以下操作/ID/工具结果在本轮工具记录里没有对应证据，")
            .append("可能未真正执行或并非工具返回 —— 以工具记录为准：");
        sb.append(String.join("；", shown));
        if (issues.size() > shown.size()) {
            sb.append(" 等 ").append(issues.size()).append(" 条");
        }
        return sb.toString();
    }

    /** 把提示挂到正文末尾（引用块，不混进结论）。 */
    public static String annotate(String answer, Result result) {
        if (answer == null || answer.isBlank()) return answer;
        if (result == null || !result.worthTelling()) return answer;
        return answer.stripTrailing() + "\n\n> " + result.note() + "\n";
    }

    // 供测试/诊断读取的判定入口
    static boolean hasToolFailureClaim(String text) {
        return text != null && TOOL_FAILURE_CLAIM.matcher(text).find();
    }

    static boolean hasForgetClaim(String text) {
        return text != null && FORGET_CLAIM.matcher(text).find();
    }

    static boolean hasFailureEvidence(String text) {
        return text != null && FAILURE_EVIDENCE.matcher(text).find();
    }
}
