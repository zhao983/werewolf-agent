/** 仅保存用户成功获取过模型的连接；不写后端、实验导出或共享知识库。 */
export interface SavedConnection {
  id: string;
  baseUrl: string;
  apiKey: string;
  savedAt: number;
}
export const CONNECTION_HISTORY_KEY = "werewolf-model-connections:v1";
export const MAX_CONNECTIONS = 20;
interface HistoryResult {
  entries: SavedConnection[];
  error: string;
}

function validConnection(baseUrl: string, apiKey: string): boolean {
  if (
    !baseUrl ||
    baseUrl.length > 4096 ||
    apiKey.length > 8192 ||
    /[\r\n]/.test(apiKey)
  )
    return false;
  try {
    const url = new URL(baseUrl);
    if (
      !["http:", "https:"].includes(url.protocol) ||
      url.username ||
      url.password ||
      url.search ||
      url.hash
    )
      return false;
    return (
      url.protocol === "https:" ||
      !apiKey ||
      ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname)
    );
  } catch {
    return false;
  }
}
export function readConnectionHistory(): HistoryResult {
  try {
    const text = localStorage.getItem(CONNECTION_HISTORY_KEY);
    if (!text) return { entries: [], error: "" };
    if (text.length > 300_000) throw new Error();
    const data = JSON.parse(text);
    if (
      data?.version !== 1 ||
      !Array.isArray(data.connections) ||
      data.connections.length > MAX_CONNECTIONS
    )
      throw new Error();
    const ids = new Set<string>(),
      pairs = new Set<string>();
    for (const entry of data.connections) {
      if (
        !entry ||
        typeof entry.id !== "string" ||
        !/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(entry.id) ||
        ids.has(entry.id) ||
        typeof entry.baseUrl !== "string" ||
        typeof entry.apiKey !== "string" ||
        !validConnection(entry.baseUrl, entry.apiKey) ||
        !Number.isSafeInteger(entry.savedAt) ||
        entry.savedAt < 0
      )
        throw new Error();
      const pair = JSON.stringify([entry.baseUrl, entry.apiKey]);
      if (pairs.has(pair)) throw new Error();
      ids.add(entry.id);
      pairs.add(pair);
    }
    // 只取白名单字段，不能将本地记录中的额外字段并入模型配置。
    return {
      entries: data.connections.map((entry: SavedConnection) => ({
        id: entry.id,
        baseUrl: entry.baseUrl,
        apiKey: entry.apiKey,
        savedAt: entry.savedAt,
      })),
      error: "",
    };
  } catch {
    return {
      entries: [],
      error:
        "连接历史无法读取或格式无效；可清空历史后重新保存。当前表单仍可使用。",
    };
  }
}
function writeHistory(entries: SavedConnection[]): HistoryResult {
  try {
    if (entries.length)
      localStorage.setItem(
        CONNECTION_HISTORY_KEY,
        JSON.stringify({ version: 1, connections: entries }),
      );
    else localStorage.removeItem(CONNECTION_HISTORY_KEY);
    return { entries, error: "" };
  } catch {
    const previous = readConnectionHistory();
    return {
      entries: previous.entries,
      error:
        "浏览器未能更新连接历史，请检查站点存储权限或空间；当前表单和已获取的模型仍可使用。",
    };
  }
}
export function rememberConnection(
  baseUrl: string,
  apiKey: string,
): HistoryResult {
  const current = readConnectionHistory();
  if (current.error) return current;
  baseUrl = baseUrl.trim().replace(/\/+$/, "");
  apiKey = apiKey.trim();
  if (!validConnection(baseUrl, apiKey))
    return {
      entries: current.entries,
      error: "此连接格式不适合保存，请检查服务地址。",
    };
  const old = current.entries.find(
    (entry) => entry.baseUrl === baseUrl && entry.apiKey === apiKey,
  );
  const entry = {
    id: old?.id ?? crypto.randomUUID(),
    baseUrl,
    apiKey,
    savedAt: Date.now(),
  };
  return writeHistory(
    [entry, ...current.entries.filter((item) => item.id !== entry.id)].slice(
      0,
      MAX_CONNECTIONS,
    ),
  );
}
export function forgetConnection(id: string): HistoryResult {
  const current = readConnectionHistory();
  return current.error
    ? current
    : writeHistory(current.entries.filter((entry) => entry.id !== id));
}
export function clearConnectionHistory(): HistoryResult {
  return writeHistory([]);
}
export function maskedKey(apiKey: string): string {
  return !apiKey
    ? "无密钥"
    : apiKey.length <= 4
      ? "已保存密钥"
      : "••••" + apiKey.slice(-4);
}
