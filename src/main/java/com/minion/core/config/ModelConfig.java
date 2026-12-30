package com.minion.core.config;

/** 模型配置项（model.json 条目，字段名 = JSON 键） */
public class ModelConfig {

    public String displayName;
    public String url;
    public String apiKey;
    /** 云桌面编号：非空时随该模型的请求发送 agile-user-id 请求头（旧配置缺省为 null，按未配置处理） */
    public String agileUserId;
    public String modelName;
    public String provider;
    public boolean thinking;
    public String reasoningEffort;
    public int maxContextTokens;

    public ModelConfig() { }

    /** 深拷贝（编辑表单用，避免污染列表中对象） */
    public ModelConfig copy() {
        ModelConfig c = new ModelConfig();
        c.displayName = displayName;
        c.url = url;
        c.apiKey = apiKey;
        c.agileUserId = agileUserId;
        c.modelName = modelName;
        c.provider = provider;
        c.thinking = thinking;
        c.reasoningEffort = reasoningEffort;
        c.maxContextTokens = maxContextTokens;
        return c;
    }
}
