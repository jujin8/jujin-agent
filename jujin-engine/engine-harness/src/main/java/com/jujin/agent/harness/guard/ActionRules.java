package com.jujin.agent.harness.guard;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@link ActionGrounding} 的静态规则表 —— **数据与匹配逻辑分离**。
 *
 * <p>这些表是"工具真实会说的措辞"的声明式清单，改动频率低于匹配算法；
 * 放在单独文件里，review 规则变更时不会被 500 行匹配逻辑淹没。
 * 可见性保持包内：外部只能通过 {@link ActionGrounding} 的 check/annotate 使用。
 */
final class ActionRules {

    private ActionRules() {}

    /**
     * 非动作的"工具结果声明"：模型复述工具输出，据此让用户相信某件事没做成。
     *
     * <p>这类话必须能在**本轮工具结果文本**里找到对应证据。只认工具真实会说的
     * 高辨识度措辞（"未知的股票代码"、"抓取被拒绝"...），普通解释
     * （"abc 不是合法代码"）不在此列，避免把常识说明判成编造。
     */
    static final List<ResultClaim> RESULT_CLAIMS = List.of(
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
            Set.of("read_document"),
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
            Set.of("get_quotes", "get_quote", "get_daily_briefing"),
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
            Set.of("data_status"), Pattern.compile("数据覆盖度\\s*[：:]")),
        new ResultClaim("数据更新状态结果",
            Pattern.compile("任务状态\\s*[：:]|还没有任何任务运行记录"),
            Set.of("data_status"),
            Pattern.compile("任务状态\\s*[：:]|还没有任何任务运行记录")),
        new ResultClaim("策略列表结果",
            Pattern.compile("可用策略\\s*\\d+\\s*个|未发现任何策略插件"),
            Set.of("list_strategies"), Pattern.compile("可用策略\\s*\\d+\\s*个|未发现任何策略插件")),
        new ResultClaim("回测能力结果",
            Pattern.compile("回测能力边界\\s*[：:]"),
            Set.of("list_strategies"), Pattern.compile("回测能力边界\\s*[：:]")),
        new ResultClaim("回测提交结果",
            Pattern.compile("回测已提交|回测未提交\\s*[：:]|未知策略\\s*[：:]"),
            Set.of("run_backtest"),
            Pattern.compile("回测已提交|回测未提交|未知策略")),
        new ResultClaim("回测查询结果",
            Pattern.compile("找不到任务|回测\\s*\\S+\\s*仍在运行|回测失败\\s*[：:]|回测完成\\s*[：:]"),
            Set.of("get_task_status"),
            Pattern.compile("找不到任务|仍在运行|回测失败|回测完成")),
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
        new ResultClaim("诊断历史结果",
            Pattern.compile("诊断历史\\s*[（(：:]|没有\\s*\\S{1,16}\\s*的诊断历史"),
            Set.of("get_diagnosis_history"),
            Pattern.compile("诊断历史\\s*[（(：:]|没有\\s*\\S{1,16}\\s*的诊断历史")),
        new ResultClaim("决策复盘结果",
            Pattern.compile("已结算决策\\s*[：:]|还没有可复盘的数据"),
            Set.of("get_track_record"),
            Pattern.compile("已结算决策\\s*[：:]|还没有可复盘的数据")),
        new ResultClaim("run 状态结果",
            Pattern.compile("run\\s+\\S+\\s*（|没有这个 run|找不到任务"),
            Set.of("get_task_status"),
            Pattern.compile("run\\s+\\S+\\s*（|没有这个 run|找不到任务")),
        new ResultClaim("投喂箱结果",
            Pattern.compile("投喂箱里有\\s*\\d+\\s*个文件|投喂箱是空的"),
            Set.of("read_document"), Pattern.compile("投喂箱里有\\s*\\d+\\s*个文件|投喂箱是空的")),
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
            Set.of("read_document"),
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


    static final List<ResultClaim> ALL_RESULT_CLAIMS = java.util.stream.Stream
        .concat(RESULT_CLAIMS.stream(), MULTILINGUAL_RESULT_CLAIMS.stream())
        .toList();

    /** 供测试/文档盘点：全部结果声明标签（顺序即执行顺序）。 */

    static final List<ActionRule> ACTION_RULES = List.of(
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
            "(启动|开始|开启|恢复|暂停|停止|停掉|取消).{0,8}(数据回填|回填数据|历史数据|补数据)"
                + "|(数据回填|回填数据).{0,6}(启动|开始|开启|恢复|暂停|停止|停掉|取消)"),
            "控制数据回填", Set.of("control_data_backfill")),
        new ActionRule(Pattern.compile(
            "(手动|立即|马上|现在).{0,8}(运行|执行|跑|触发).{0,8}(定时任务|提醒|任务)"
                + "|(运行|执行|跑|触发).{0,8}(定时任务|提醒).{0,6}(一次|现在|立即|马上)"),
            "手动运行定时任务", Set.of("schedule_run")),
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

    static final Pattern COMPLETION = Pattern.compile("已|已经|刚刚|成功|完成|好了|搞定|了");

    /**
     * 一条动作声明对应的工具集合。
     *
     * @param requireAll true = 必须**同时**出现这些工具（如"修改定时任务" = 取消旧的 + 创建新的）
     */

    record ActionRule(Pattern claim, String label, Set<String> tools, boolean requireAll) {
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
    record ResultClaim(String label, Pattern claim, Set<String> tools, Pattern evidence) {
        ResultClaim {
            tools = Set.copyOf(tools);
        }
    }
}
