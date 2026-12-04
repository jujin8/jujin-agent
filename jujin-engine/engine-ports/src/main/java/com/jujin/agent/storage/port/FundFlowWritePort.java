package com.jujin.agent.storage.port;

import java.time.LocalDate;

/** 资金流文本采集写入端口。 */
public interface FundFlowWritePort {
    void append(String code, String content, LocalDate date);
}
