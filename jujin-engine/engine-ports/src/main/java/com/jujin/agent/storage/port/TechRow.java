package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Map;

public record TechRow(String code, LocalDate asOf, String indicatorsJson) {}
