// Installed before the library is imported: Diffusers.js captures a fetch reference when its modules
// are evaluated, so a wrapper added afterwards would be bypassed and requests would leave for the Hub.
export const diag = { entries: [], failure: null, limit: 80 };

export function diagText() {
  const lines = [];
  lines.push("origin: " + location.origin);
  lines.push("ua: " + navigator.userAgent);
  lines.push("webgpu: " + (navigator.gpu ? "present" : "missing"));
  if (diag.failure) {
    lines.push("");
    lines.push("FAILURE: " + diag.failure.message);
    if (diag.failure.stack) lines.push(diag.failure.stack);
  }
  lines.push("");
  lines.push("requests (" + diag.entries.length + "):");
  for (const entry of diag.entries) {
    lines.push("- " + entry.method + " " + entry.target + (entry.range ? "  range=" + entry.range : ""));
    lines.push("  -> " + (entry.status === null ? "no response" : entry.status) + "  " + entry.ms + "ms" + (entry.error ? "  error=" + entry.error : ""));
    const headers = entry.headers || {};
    const keys = Object.keys(headers);
    if (keys.length) lines.push("  headers: " + keys.map(key => key + ": " + headers[key]).join(" | "));
  }
  return lines.join("\n");
}

const realFetch = window.fetch.bind(window);
window.fetch = async function (input, init) {
  const raw = typeof input === "string" ? input : (input && input.url) || String(input);
  const options = init || {};
  const method = String(options.method || (input && input.method) || "GET").toUpperCase();
  let target = raw;
  try {
    const parsed = new URL(raw, location.href);
    if (parsed.hostname.endsWith("huggingface.co")) target = location.origin + parsed.pathname;
  } catch (error) { /* relative or odd URL: leave it alone */ }
  const range = options.headers ? new Headers(options.headers).get("range") : null;
  const started = performance.now();
  try {
    const response = await realFetch(target, options);
    const headers = {};
    response.headers.forEach((value, key) => { headers[key] = value; });
    diag.entries.push({ method, target, range, status: response.status, headers, ms: Math.round(performance.now() - started) });
    if (diag.entries.length > diag.limit) diag.entries.shift();
    return response;
  } catch (error) {
    diag.entries.push({ method, target, range, status: null, headers: {}, ms: Math.round(performance.now() - started), error: String(error) });
    if (diag.entries.length > diag.limit) diag.entries.shift();
    throw error;
  }
};
