import { DiffusionPipeline, Generator } from "@huggingface/diffusers";

// The page and the weights come from the app's own loopback origin, so the loader sees the headers a
// real server writes. Nothing is fetched from the network for weights.
const ORIGIN = location.origin;
const MODEL_ROOT = ORIGIN + "/model";
const bridge = window.Bridge || null;

// Everything the loader fetches passes through here, so the panel can show exactly what failed.
const diag = { entries: [], failure: null, limit: 80 };
function diagText() {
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
function diagRecord(entry) {
  diag.entries.push(entry);
  if (diag.entries.length > diag.limit) diag.entries.shift();
}
const realFetch = window.fetch.bind(window);
window.fetch = async function (input, init) {
  const raw = typeof input === "string" ? input : (input && input.url) || String(input);
  const options = init || {};
  const method = String(options.method || (input && input.method) || "GET").toUpperCase();
  let target = raw;
  try {
    const parsed = new URL(raw, location.href);
    if (parsed.hostname === "huggingface.co" || parsed.hostname === "cdn-lfs.huggingface.co") {
      target = ORIGIN + parsed.pathname;
    }
  } catch (error) { /* relative or odd URL: leave it alone */ }
  const range = options.headers ? new Headers(options.headers).get("range") : null;
  const started = performance.now();
  try {
    const response = await realFetch(target, options);
    const headers = {};
    response.headers.forEach((value, key) => { headers[key] = value; });
    diagRecord({ method, target, range, status: response.status, headers, ms: Math.round(performance.now() - started) });
    return response;
  } catch (error) {
    diagRecord({ method, target, range, status: null, headers: {}, ms: Math.round(performance.now() - started), error: String(error) });
    throw error;
  }
};
const $ = id => document.getElementById(id);

let size = 512;
let count = 1;
let pipe = null;
let busy = false;
let pollTimer = null;
let cancelRequested = false;
let images = [];

const fmtGB = bytes => (bytes / 1073741824).toFixed(2) + " جيجا";
const fmtMB = bytes => (bytes / 1048576).toFixed(0) + " ميجا";
const fmtTime = seconds => {
  if (!isFinite(seconds) || seconds <= 0) return "";
  if (seconds < 60) return Math.round(seconds) + " ثانية";
  const minutes = Math.round(seconds / 60);
  return minutes + " دقيقة";
};

function bridgeCall(name, ...args) {
  if (!bridge) return null;
  try { return bridge[name](...args); } catch (error) { console.warn(name, error); return null; }
}

function parse(json) {
  try { return JSON.parse(json); } catch (error) { return null; }
}

function showModel(state) {
  const dot = $("modelDot");
  const title = $("modelTitle");
  const note = $("modelNote");
  const bar = $("bar");
  const barFill = $("barFill");
  const barText = $("barText");
  const downloadBtn = $("downloadBtn");
  const cancelBtn = $("cancelBtn");

  bar.hidden = true; barText.hidden = true; downloadBtn.hidden = true; cancelBtn.hidden = true;

  if (!state) {
    dot.className = "dot bad";
    title.textContent = "مش قادر أقرا حالة الموديل";
    note.textContent = "التطبيق مفتوح من غير الجسر بتاعه. جرّب تقفله وتفتحه تاني.";
    return;
  }

  if (state.downloading) {
    dot.className = "dot busy";
    title.textContent = "بينزّل الموديل";
    const done = state.done || 0;
    const total = state.total || 0;
    const percent = total ? Math.min(100, (done / total) * 100) : 0;
    bar.hidden = false;
    barFill.style.width = percent.toFixed(1) + "%";
    barText.hidden = false;
    const speed = state.speed > 0 ? " · " + fmtMB(state.speed) + "/ث" : "";
    const eta = state.speed > 0 && total > done ? " · فاضل " + fmtTime((total - done) / state.speed) : "";
    barText.textContent = fmtGB(done) + " من " + fmtGB(total) + speed + eta;
    note.textContent = "سيب التطبيق مفتوح والشاشة شغالة. لو قفلته، بيكمّل من حيث وقف لما تفتحه تاني.";
    cancelBtn.hidden = false;
    $("composer").hidden = true;
    return;
  }

  if (state.error) {
    dot.className = "dot bad";
    title.textContent = "التنزيل وقف";
    note.textContent = state.error;
    downloadBtn.hidden = false;
    downloadBtn.textContent = "كمّل التنزيل";
    $("composer").hidden = state.bytes < (state.total || 1);
    return;
  }

  if (state.installed) {
    dot.className = "dot ok";
    title.textContent = "الموديل جاهز على الجهاز";
    note.textContent = fmtGB(state.bytes) + " في مساحة التطبيق الخاصة · التنزيل اتخطى، مش محتاج نت.";
    $("composer").hidden = false;
    return;
  }

  dot.className = "dot";
  title.textContent = "الموديل لسه مش على الجهاز";
  note.textContent = "التنزيل مرة واحدة: " + fmtGB(state.total || 0) + ". بعد كده التوليد بيشتغل من غير نت خالص.";
  downloadBtn.hidden = false;
  downloadBtn.textContent = "نزّل الموديل";
  $("composer").hidden = true;
}

function refresh() {
  const state = parse(bridgeCall("state"));
  showModel(state);
  if (state && state.installed) {
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
  }
  return state;
}

function startDownload() {
  bridgeCall("download");
  if (!pollTimer) pollTimer = setInterval(refresh, 700);
  refresh();
}

function stopDownload() {
  bridgeCall("cancel");
  refresh();
}

async function blobToBase64(blob) {
  const bytes = new Uint8Array(await blob.arrayBuffer());
  let binary = "";
  const step = 0x8000;
  for (let i = 0; i < bytes.length; i += step) {
    binary += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
  }
  return btoa(binary);
}

async function saveImage(prompt, blob, width, height) {
  const id = bridgeCall("saveBegin", prompt, width, height);
  if (!id || id.startsWith("ERR")) return null;
  const base64 = await blobToBase64(blob);
  const step = 900000;
  for (let i = 0; i < base64.length; i += step) {
    const result = bridgeCall("saveChunk", base64.slice(i, i + step));
    if (result !== "OK") { bridgeCall("saveEnd"); return null; }
  }
  const finished = bridgeCall("saveEnd");
  return finished && finished.startsWith("OK") ? id : null;
}

function loadGallery() {
  const list = parse(bridgeCall("list")) || [];
  images = list;
  const wrap = $("galleryWrap");
  const grid = $("gallery");
  $("galleryCount").textContent = list.length ? "(" + list.length + ")" : "";
  wrap.hidden = list.length === 0;
  grid.textContent = "";
  for (const item of list) {
    const cell = document.createElement("button");
    cell.className = "thumb";
    cell.style.padding = "0";
    cell.style.margin = "0";
    cell.style.background = "#0e0d0c";
    const img = document.createElement("img");
    img.loading = "lazy";
    img.alt = item.prompt || "";
    img.src = "/gallery/" + item.id + ".png";
    cell.appendChild(img);
    cell.addEventListener("click", () => openViewer(item));
    grid.appendChild(cell);
  }
}

function openViewer(item) {
  $("viewer").hidden = false;
  $("viewerImg").src = "/gallery/" + item.id + ".png";
  $("viewerPrompt").textContent = item.prompt || "";
  $("saveBtn").onclick = () => {
    const result = bridgeCall("export", item.id);
    $("saveBtn").textContent = result && result.startsWith("OK") ? "اتحفظت في التنزيلات" : "مقدرتش أحفظ";
    setTimeout(() => { $("saveBtn").textContent = "احفظ في التنزيلات"; }, 1800);
  };
}

function setStatus(title, note, percent, detail) {
  $("statusCard").hidden = false;
  $("statusTitle").textContent = title;
  $("statusNote").textContent = note;
  $("genFill").style.width = Math.max(0, Math.min(100, percent)) + "%";
  $("genText").textContent = detail || "";
}

function fail(title, note) {
  $("statusCard").hidden = true;
  $("errorCard").hidden = false;
  $("errorTitle").textContent = title;
  $("errorNote").textContent = note;
  $("go").disabled = false;
  $("stopGen").hidden = true;
  busy = false;
  // Repair is a re-check, not a re-download: the app only fetches files that are missing or short.
  $("repairBtn").hidden = false;
}

function openDiag() {
  $("diagPanel").hidden = false;
  $("diagText").textContent = diagText();
}

function repair() {
  $("repairBtn").hidden = true;
  $("errorNote").textContent = "بيفحص الملفات اللي على الجهاز، وبينزّل الناقص بس.";
  bridgeCall("download");
  if (!pollTimer) pollTimer = setInterval(refresh, 700);
}

async function loadPipeline(onStage) {
  if (pipe) return pipe;
  onStage("بحمّل الموديل على الكارت…", 6, "");
  const loaded = await DiffusionPipeline.from_pretrained(MODEL_ROOT, {
    device_map: "cpu",
    progress_callback: (stage, step, total) => {
      const percent = total ? (step / total) * 40 + 6 : 6;
      onStage("بحمّل الموديل على الكارت…", percent, stage + (total ? " " + step + "/" + total : ""));
    },
  });
  try { loaded.enable_model_cpu_offload(); } catch (error) { console.warn("offload", error); }
  pipe = loaded;
  return pipe;
}

async function generate() {
  if (busy) return;
  const prompt = $("prompt").value.trim();
  if (!prompt) { $("prompt").focus(); return; }
  localStorage.setItem("prompt", prompt);

  busy = true;
  cancelRequested = false;
  $("errorCard").hidden = true;
  $("go").disabled = true;
  $("stopGen").hidden = false;
  setStatus("بجهّز الموديل", "أول مرة بتحمّل الأوزان على كارت الشاشة، وبعدها أسرع شوية.", 3, "");

  const started = performance.now();
  try {
    const pipeline = await loadPipeline((title, percent, detail) => setStatus(title, "استنى، مفيش حاجة تتعمل في الوقت ده.", percent, detail));

    for (let i = 0; i < count; i++) {
      if (cancelRequested) break;
      const seed = (Date.now() + i * 7919) % 2147483647;
      const base = (i / count) * 100;
      const span = 100 / count;
      setStatus(
        count > 1 ? "بيعمل صورة " + (i + 1) + " من " + count : "بيعمل الصورة",
        "دي مش سريعة: ممكن تاخد من دقيقة لعدة دقايق على الموبايل.",
        base + span * 0.05,
        ""
      );
      const { images: made } = await pipeline({
        prompt,
        width: size,
        height: size,
        num_inference_steps: 4,
        generator: new Generator().manual_seed(seed),
        progress_callback: (stage, step, total) => {
          const ratio = total ? step / total : 0;
          setStatus(
            count > 1 ? "بيعمل صورة " + (i + 1) + " من " + count : "بيعمل الصورة",
            "دي مش سريعة: ممكن تاخد من دقيقة لعدة دقايق على الموبايل.",
            base + span * (0.05 + ratio * 0.9),
            stage + (total ? " · " + step + "/" + total : "")
          );
        },
      });
      if (cancelRequested) break;
      const blob = await made[0].toBlob();
      const saved = await saveImage(prompt, blob, size, size);
      if (!saved) throw new Error("الصورة اتعملت بس مقدرتش أحفظها على الجهاز");
      loadGallery();
    }

    $("statusCard").hidden = true;
    const minutes = ((performance.now() - started) / 60000).toFixed(1);
    $("foot").textContent = "آخر شغل خلص في " + minutes + " دقيقة · " + size + " بكسل";
  } catch (error) {
    const message = String((error && error.message) || error);
    diag.failure = { message, stack: (error && error.stack) || "", at: new Date().toISOString() };
    if (/out of memory|allocation|device lost/i.test(message)) {
      pipe = null;
      fail("الكارت مش قادر يكمل", "الموديل كبير على الرام المتاح. اقفل تطبيقات تانية وجرّب تاني، أو جرّب 512.");
    } else if (/abort/i.test(message)) {
      $("statusCard").hidden = true;
    } else {
      fail("حصلت مشكلة", message.slice(0, 400));
    }
  } finally {
    busy = false;
    $("go").disabled = false;
    $("stopGen").hidden = true;
  }
}

function wire() {
  $("downloadBtn").addEventListener("click", startDownload);
  $("cancelBtn").addEventListener("click", stopDownload);
  $("go").addEventListener("click", generate);
  $("stopGen").addEventListener("click", () => { cancelRequested = true; $("stopGen").disabled = true; });
  $("closeViewer").addEventListener("click", () => { $("viewer").hidden = true; });
  $("repairBtn").addEventListener("click", repair);
  $("diagBtn").addEventListener("click", openDiag);
  $("diagClose").addEventListener("click", () => { $("diagPanel").hidden = true; });
  $("diagCopy").addEventListener("click", () => {
    const text = diagText();
    const result = bridgeCall("copy", text);
    if (result === "OK") {
      $("diagCopy").textContent = "اتنسخ";
    } else if (navigator.clipboard) {
      navigator.clipboard.writeText(text).then(() => { $("diagCopy").textContent = "اتنسخ"; }, () => { $("diagCopy").textContent = "مقدرتش"; });
    }
    setTimeout(() => { $("diagCopy").textContent = "انسخ التفاصيل"; }, 1800);
  });

  for (const chip of $("sizeChips").children) {
    chip.addEventListener("click", () => {
      for (const other of $("sizeChips").children) other.classList.remove("on");
      chip.classList.add("on");
      size = Number(chip.dataset.size);
    });
  }
  for (const chip of $("countChips").children) {
    chip.addEventListener("click", () => {
      for (const other of $("countChips").children) other.classList.remove("on");
      chip.classList.add("on");
      count = Number(chip.dataset.count);
    });
  }

  const saved = localStorage.getItem("prompt");
  if (saved) $("prompt").value = saved;
}

async function boot() {
  wire();
  loadGallery();
  const info = parse(bridgeCall("info"));
  if (info) $("foot").textContent = (info.model || "") + " · أندرويد " + (info.android || "") + " · WebView " + (info.webview || "");
  if (!navigator.gpu) {
    fail("مفيش WebGPU", "المتصفح جوه التطبيق مش بيوفر WebGPU على الموبايل ده، فالتوليد مش هيشتغل.");
    $("modelCard").hidden = true;
    return;
  }
  const state = refresh();
  // Keep reading the native state while the model is not on the device yet: a download started
  // before the app was closed picks up where it stopped, and the screen should show that.
  if (state && !state.installed && !pollTimer) pollTimer = setInterval(refresh, 700);
}

boot();
