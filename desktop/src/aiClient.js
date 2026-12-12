class AiClient {
  constructor(configStore) {
    this.config = configStore;
    this.activeController = null;
  }

  getConfig() {
    const cfg = this.config.getAiConfig();
    return {
      ...cfg,
      autoTrigger: cfg.autoTrigger !== false,
      delayMs: Number(cfg.delayMs) || 750,
      maxTokens: Number(cfg.maxTokens) || 128,
      configured: !!(cfg.apiKey && String(cfg.apiKey).trim()),
      visionConfigured: !!(cfg.visionApiKey && String(cfg.visionApiKey).trim())
    };
  }

  saveConfig(jsonStr) {
    try {
      const obj = typeof jsonStr === 'string' ? JSON.parse(jsonStr) : jsonStr;
      this.config.saveAiConfig(obj);
      return { ok: true, ...this.getConfig() };
    } catch (e) {
      return { ok: false, error: '配置格式错误: ' + e.message };
    }
  }

  cancel() {
    if (this.activeController) {
      try { this.activeController.abort(); } catch (_) {}
      this.activeController = null;
    }
  }

  _normalizeEndpoint(baseUrl) {
    const b = String(baseUrl || 'https://api.deepseek.com/v1').trim().replace(/\/+$/, '');
    if (b.endsWith('/chat/completions')) return b;
    return b + '/chat/completions';
  }

  async _chatCompletion({ baseUrl, apiKey, model, messages, maxTokens = 1024, temperature = 0.2 }) {
    if (!apiKey || !String(apiKey).trim()) {
      throw new Error('请先在「设置 → AI 补全与助手」中填入 API Key');
    }
    const url = this._normalizeEndpoint(baseUrl);
    // GLM-4V-Flash enforces max_tokens in [1, 1024]
    const safeMaxTokens = /glm-4v/i.test(model || '') ? Math.min(maxTokens, 1024) : maxTokens;

    this.cancel();
    const ctrl = new AbortController();
    this.activeController = ctrl;
    const timer = setTimeout(() => ctrl.abort(), 45000);
    try {
      const resp = await fetch(url, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'Authorization': `Bearer ${String(apiKey).trim()}`
        },
        body: JSON.stringify({
          model: model || 'deepseek-chat',
          messages,
          max_tokens: safeMaxTokens,
          temperature
        }),
        signal: ctrl.signal
      });
      const text = await resp.text();
      if (!resp.ok) {
        let detail = text;
        try {
          const j = JSON.parse(text);
          detail = (j.error && (j.error.message || JSON.stringify(j.error))) || text;
        } catch (_) {}
        throw new Error(`HTTP ${resp.status}: ${detail}`);
      }
      const data = JSON.parse(text);
      const content = data.choices?.[0]?.message?.content || '';
      return { content, model: data.model || model };
    } finally {
      clearTimeout(timer);
      if (this.activeController === ctrl) this.activeController = null;
    }
  }

  async testConnection(overrideJson, isVision = false) {
    try {
      let cfg = this.getConfig();
      if (overrideJson) {
        try { cfg = { ...cfg, ...JSON.parse(overrideJson) }; } catch (_) {}
      }
      const baseUrl = isVision ? (cfg.visionBaseUrl || cfg.baseUrl) : cfg.baseUrl;
      const apiKey = isVision ? (cfg.visionApiKey || cfg.apiKey) : cfg.apiKey;
      const model = isVision ? (cfg.visionModel || 'glm-4v-flash') : (cfg.model || 'deepseek-chat');
      const t0 = Date.now();
      const res = await this._chatCompletion({
        baseUrl,
        apiKey,
        model,
        messages: [{ role: 'user', content: '回复 OK' }],
        maxTokens: 16,
        temperature: 0
      });
      return { ok: true, latencyMs: Date.now() - t0, model: res.model, reply: res.content.trim() };
    } catch (e) {
      return { ok: false, error: e.message };
    }
  }

  async complete(reqId, prefix, suffix, fileName) {
    const t0 = Date.now();
    try {
      const cfg = this.getConfig();
      if (!cfg.configured) return { reqId, ok: false, error: '未配置 API Key' };
      const pTail = String(prefix || '').slice(-1500);
      const sHead = String(suffix || '').slice(0, 400);
      const prompt = `你是 C/C++ 代码补全引擎。根据光标前后的代码，只输出光标处应插入的后续代码片段（不要 Markdown 代码块，不要解释，不要重复光标前已有的代码）。
文件: ${fileName || 'main.cpp'}
<PREFIX>
${pTail}
</PREFIX>
<SUFFIX>
${sHead}
</SUFFIX>`;
      const res = await this._chatCompletion({
        baseUrl: cfg.baseUrl,
        apiKey: cfg.apiKey,
        model: cfg.model,
        messages: [
          { role: 'system', content: '只返回纯净的 C/C++ 代码补全文本，严禁包含 ``` 标记或任何解释。' },
          { role: 'user', content: prompt }
        ],
        maxTokens: Math.max(32, Math.min(512, Number(cfg.maxTokens) || 128)),
        temperature: 0.1
      });
      const text = res.content.replace(/^```[a-zA-Z]*\r?\n?/, '').replace(/\r?\n?```$/, '');
      return { reqId, ok: true, suggestion: text, latencyMs: Date.now() - t0 };
    } catch (e) {
      if (e && e.name === 'AbortError') return { reqId, cancelled: true };
      return { reqId, ok: false, error: e.message };
    }
  }

  async explainError(code, fileName, compilerLog) {
    try {
      const cfg = this.getConfig();
      const res = await this._chatCompletion({
        baseUrl: cfg.baseUrl,
        apiKey: cfg.apiKey,
        model: cfg.model,
        messages: [
          { role: 'system', content: '你是耐心的 C/C++ 编译排错助手，请用简洁中文指出错误原因与修复代码。' },
          { role: 'user', content: `文件: ${fileName}\n编译报错:\n${compilerLog}\n\n代码:\n${code}` }
        ],
        maxTokens: 1200,
        temperature: 0.2
      });
      return { ok: true, answer: res.content, explanation: res.content };
    } catch (e) {
      return { ok: false, error: e.message };
    }
  }

  async chat(reqId, messagesJson, currentCode, fileName, lastRunLog, hasImage, persona, extraPrompt, preferPatch) {
    const t0 = Date.now();
    try {
      const cfg = this.getConfig();
      const rawMsgs = JSON.parse(messagesJson || '[]');
      const useVision = !!hasImage && !!(cfg.visionApiKey || cfg.apiKey);
      const baseUrl = useVision ? (cfg.visionBaseUrl || cfg.baseUrl) : cfg.baseUrl;
      const apiKey = useVision ? (cfg.visionApiKey || cfg.apiKey) : cfg.apiKey;
      const model = useVision ? (cfg.visionModel || cfg.model) : cfg.model;

      const sysParts = [
        (persona || cfg.customPersona || '').trim() || '你是 C酱酱 喵次元 IDE 内置的资深 C/C++ 编程助手，擅长算法查错、代码重构和题目讲解。请使用清晰的 Markdown 格式回复。'
      ];
      if (preferPatch !== false) {
        sysParts.push('当你需要修改用户现有代码时，请优先使用局部补丁代码块（不要贴整个文件），严格采用如下格式：\n```cpp\n<<<<<<< SEARCH\n原代码片段\n=======\n修改后代码片段\n>>>>>>> REPLACE\n```');
      }
      if ((extraPrompt || cfg.customPrompt || '').trim()) {
        sysParts.push('用户附加要求：' + (extraPrompt || cfg.customPrompt).trim());
      }
      if (currentCode) {
        sysParts.push(`当前打开的文件 (${fileName || 'main.cpp'}):\n\`\`\`cpp\n${String(currentCode).slice(0, 12000)}\n\`\`\``);
      }
      if (lastRunLog) {
        sysParts.push(`最近一次编译/运行日志:\n${String(lastRunLog).slice(0, 3000)}`);
      }

      const apiMsgs = [{ role: 'system', content: sysParts.join('\n\n') }];
      for (const m of rawMsgs) {
        if (m.role !== 'user' && m.role !== 'assistant') continue;
        if (m.image && useVision) {
          apiMsgs.push({
            role: m.role,
            content: [
              { type: 'text', text: m.text || '请分析这张题目图片并检查我的代码' },
              { type: 'image_url', image_url: { url: m.image } }
            ]
          });
        } else {
          apiMsgs.push({ role: m.role, content: m.text || '' });
        }
      }

      const res = await this._chatCompletion({
        baseUrl,
        apiKey,
        model,
        messages: apiMsgs,
        maxTokens: useVision ? 1024 : 2048,
        temperature: 0.3
      });
      return { reqId, ok: true, reply: res.content, model: res.model, latencyMs: Date.now() - t0 };
    } catch (e) {
      return { reqId, ok: false, error: e.message };
    }
  }

  async generateTests(reqId, problemText, imageDataUrl, currentCode, fileName) {
    try {
      const cfg = this.getConfig();
      const hasImg = !!(imageDataUrl && String(imageDataUrl).startsWith('data:'));
      const baseUrl = hasImg ? (cfg.visionBaseUrl || cfg.baseUrl) : cfg.baseUrl;
      const apiKey = hasImg ? (cfg.visionApiKey || cfg.apiKey) : cfg.apiKey;
      const model = hasImg ? (cfg.visionModel || cfg.model) : cfg.model;

      const instruction = `请根据以下编程题目生成 4~5 组高质量测试数据（含样例、常规、边界、极端），并给出一份正确高效的标准 C++17 参考代码 stdCode（用于自动校验期望输出）。
严格只输出 JSON，不要多余文字，格式：
{"stdCode":"完整C++代码","cases":[{"name":"样例1","input":"输入内容","expected":"期望输出"}]}`;

      const userContent = hasImg
        ? [
            { type: 'text', text: instruction + (problemText ? `\n题目补充：\n${problemText}` : '') },
            { type: 'image_url', image_url: { url: imageDataUrl } }
          ]
        : `${instruction}\n\n题目描述：\n${problemText || ''}\n\n当前用户代码 (${fileName || 'main.cpp'}):\n${currentCode || ''}`;

      const res = await this._chatCompletion({
        baseUrl,
        apiKey,
        model,
        messages: [{ role: 'user', content: userContent }],
        maxTokens: hasImg ? 1024 : 2048,
        temperature: 0.2
      });

      const cleaned = res.content.replace(/^```json\s*/i, '').replace(/^```\s*/i, '').replace(/\s*```$/, '').trim();
      const firstBrace = cleaned.indexOf('{');
      const lastBrace = cleaned.lastIndexOf('}');
      const parsed = JSON.parse(firstBrace >= 0 && lastBrace > firstBrace ? cleaned.slice(firstBrace, lastBrace + 1) : cleaned);
      return { reqId, ok: true, cases: parsed.cases || [], stdCode: parsed.stdCode || '', model: res.model };
    } catch (e) {
      return { reqId, ok: false, error: '生成测试数据失败: ' + e.message };
    }
  }
}

module.exports = AiClient;
