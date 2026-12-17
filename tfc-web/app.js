// Fare-aware accessibility: web interface for TfC's engine service. Plain JavaScript, no build step.
import { contours } from "https://cdn.jsdelivr.net/npm/d3-contour@4/+esm";

const API = "";                        // same origin as the engine service
const NO_LIMIT = 100000000;            // fare cap standing for "no fare limit", in minor units
const $ = (id) => document.getElementById(id);

const state = {
  cities: [], city: null, origin: null, result: null, caps: [], lastMillis: null, request: null, running: false,
};

// ---------------------------------------------------------------- map

const map = new maplibregl.Map({
  container: "map",
  style: "https://basemaps.cartocdn.com/gl/positron-gl-style/style.json",
  center: [31.24, 30.04], zoom: 10.5,
});
map.addControl(new maplibregl.NavigationControl({ showCompass: false }), "top-right");
map.addControl(new maplibregl.ScaleControl({ unit: "metric" }), "bottom-right");
const marker = new maplibregl.Marker({ color: "#1441BC", draggable: true });
marker.on("dragend", () => setOrigin(marker.getLngLat()));
const popup = new maplibregl.Popup({ closeButton: false, closeOnClick: false, offset: 8 });

map.on("load", () => {
  const empty = { type: "FeatureCollection", features: [] };
  map.addSource("bounds", { type: "geojson", data: empty });
  map.addLayer({ id: "bounds", type: "line", source: "bounds",
    paint: { "line-color": "#A4A4A4", "line-width": 1, "line-dasharray": [3, 3] } });
  // Every budget as a light fill: higher budgets reach further and contain lower ones, so the shading deepens
  // towards the areas reachable on smaller budgets. The selected budget is filled and outlined.
  map.addSource("budgets", { type: "geojson", data: empty });
  map.addSource("selected", { type: "geojson", data: empty });
  map.addLayer({ id: "budgets-fill", type: "fill", source: "budgets",
    paint: { "fill-color": "#FAAF65", "fill-opacity": 0.22 } });
  map.addLayer({ id: "selected-fill", type: "fill", source: "selected",
    paint: { "fill-color": "#EE7D2F", "fill-opacity": 0.35 } });
  map.addLayer({ id: "selected-line", type: "line", source: "selected",
    paint: { "line-color": "#ED7D2D", "line-width": 2 } });
  loadCities();
});

map.on("click", (e) => setOrigin(e.lngLat));
map.on("mousemove", (e) => showCell(e.lngLat));
map.on("mouseout", () => { popup.remove(); });

// ---------------------------------------------------------------- cities

async function loadCities () {
  try {
    const response = await fetch(API + "/cities");
    state.cities = await response.json();
  } catch (e) {
    showError("Cannot reach the engine service: " + e.message);
    return;
  }
  const select = $("city");
  select.innerHTML = "";
  for (const c of state.cities) {
    const option = document.createElement("option");
    option.value = c.id;
    option.textContent = c.name || c.id;
    select.appendChild(option);
  }
  selectCity(state.cities[0]?.id);
}

function selectCity (id) {
  const city = state.cities.find((c) => c.id === id);
  state.city = city;
  if (!city) return;
  $("date").value = city.defaultDate || "";
  document.querySelectorAll(".currency").forEach((e) => (e.textContent = city.currency));
  const ready = city.status === "READY";
  $("city-status").textContent = ready
    ? `${city.stops.toLocaleString("en-GB")} stops and hop points`
    : `Network ${city.status.toLowerCase()}; this page will retry.`;
  if (!ready) { setTimeout(loadCities, 10000); return; }
  const [w, s, e, n] = city.bounds;
  map.getSource("bounds").setData({ type: "Feature", geometry: { type: "Polygon",
    coordinates: [[[w, s], [e, s], [e, n], [w, n], [w, s]]] } });
  if (!state.origin) map.fitBounds([[w, s], [e, n]], { padding: 20, duration: 0 });
  $("about").innerHTML = aboutText(city);
  updateRunButton();
}
$("city").addEventListener("change", (e) => selectCity(e.target.value));

function aboutText (city, provenance) {
  const lines = [];
  if (city.notes) lines.push(`<strong>Note:</strong> ${escapeHtml(city.notes)}`);
  lines.push(`Network ${city.networkKey}, built by R5 ${short(city.networkBuiltByCommit)}.`);
  if (provenance) {
    lines.push(`Last result: ${provenance.router}, R5 ${short(provenance.r5Commit)}.`);
    const f = provenance.fareSettings;
    if (f) {
      const defaults = Object.entries(f.defaultFareByAgency || {}).map(([a, v]) => `${a} ${money(v * 100)}`);
      if (f.defaultFare != null) defaults.push(`other routes ${money(f.defaultFare * 100)}`);
      if (defaults.length) lines.push(`Rides without a GTFS fare cost: ${defaults.join(", ")}.`);
    }
  }
  lines.push("Basemap © OpenStreetMap contributors © CARTO. Routing: R5 by Conveyal, extended by TfC.");
  return lines.map((l) => `<p>${l}</p>`).join("");
}

// ---------------------------------------------------------------- requests

function setOrigin (lngLat) {
  state.origin = { lat: lngLat.lat, lon: lngLat.lng };
  marker.setLngLat(lngLat).addTo(map);
  run();
}

function readCaps () {
  const text = $("budgets").value.trim();
  if (!text) return [];
  const caps = text.split(/[,;\s]+/).filter(Boolean).map((t) => Math.round(parseFloat(t) * 100));
  if (caps.some((c) => !Number.isFinite(c) || c < 0)) throw new Error("Budgets must be numbers, such as 10, 15, 20.");
  if ($("no-limit").checked) caps.push(NO_LIMIT);
  return [...new Set(caps)].sort((a, b) => a - b);
}

function updateRunButton () {
  const b = $("run");
  b.disabled = !state.origin || state.running || state.city?.status !== "READY";
  b.textContent = state.running ? "Calculating…" : state.origin ? "Recalculate" : "Click the map to choose an origin";
}
$("run").addEventListener("click", run);

async function run () {
  if (!state.origin || !state.city || state.running) return;
  let caps;
  try { caps = readCaps(); } catch (e) { showError(e.message); return; }
  hideError();
  const request = {
    city: state.city.id, lat: state.origin.lat, lon: state.origin.lon, date: $("date").value,
    fromTime: $("from").value, toTime: $("to").value, maxTripMinutes: +$("max-trip").value,
    fareCaps: caps,
  };
  if (caps.length) request.samples = +$("samples").value;
  state.running = true;
  updateRunButton();
  const stopProgress = startProgress(request);
  try {
    const response = await fetch(API + "/isochrone", {
      method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(request),
    });
    const body = await response.json();
    if (!response.ok) throw new Error(body.error || response.statusText);
    state.result = body;
    state.request = request;
    state.caps = body.results.map((r) => r.fareCap);
    state.lastMillis = body.computeMillis;
    showResult();
  } catch (e) {
    showError(e.message);
  } finally {
    stopProgress();
    state.running = false;
    updateRunButton();
  }
}

// The service does not report progress, so the bar follows the time the last request took (or a guess).
function startProgress (request) {
  const expected = state.lastMillis || (request.fareCaps.length ? 6000 * (request.samples / 5) : 7000);
  const start = performance.now();
  $("progress").hidden = false;
  const tick = () => {
    const elapsed = performance.now() - start;
    const fraction = 1 - Math.exp(-elapsed / expected);       // approaches the end without reaching it
    $("progress").querySelector(".fill").style.width = `${Math.round(fraction * 100)}%`;
    $("progress-text").textContent = `${(elapsed / 1000).toFixed(0)} s (usually about ${Math.round(expected / 1000)} s)`;
  };
  tick();
  const timer = setInterval(tick, 250);
  return () => { clearInterval(timer); $("progress").hidden = true; };
}

// ---------------------------------------------------------------- results

function showResult () {
  const r = state.result;
  $("view").hidden = false;
  const cutoff = $("cutoff");
  cutoff.max = r.request.maxTripMinutes;
  if (+cutoff.value > +cutoff.max) cutoff.value = cutoff.max;
  const budget = $("budget");
  budget.max = state.caps.length - 1;
  if (+budget.value > +budget.max) budget.value = budget.max;
  budget.disabled = state.caps.length < 2;
  $("about").innerHTML = aboutText(state.city, r.provenance);
  $("computed").textContent = `Calculated in ${(r.computeMillis / 1000).toFixed(1)} s from ${r.request.samples}`
    + ` departure times between ${r.request.fromTime} and ${r.request.toTime} on ${r.request.date}.`;
  redraw();
  if (fitNext) {
    // Zoom to everything reached within the longest trip on the highest budget.
    const last = r.results[r.results.length - 1];
    const all = isochrone(last.travelTimes[0], r.grid, r.request.maxTripMinutes, last.fareCap, 0);
    const b = bbox(all.geometry.coordinates);
    if (b) map.fitBounds(b, { padding: 40, maxZoom: 13 });
    fitNext = false;
  }
}

let fitNext = true;
function bbox (multiPolygon) {
  let w = Infinity, s = Infinity, e = -Infinity, n = -Infinity;
  for (const polygon of multiPolygon) for (const [x, y] of polygon[0]) {
    w = Math.min(w, x); e = Math.max(e, x); s = Math.min(s, y); n = Math.max(n, y);
  }
  return Number.isFinite(w) ? [[w, s], [e, n]] : null;
}

$("cutoff").addEventListener("input", redraw);
$("budget").addEventListener("input", redraw);
$("show-others").addEventListener("change", redraw);

function redraw () {
  const r = state.result;
  if (!r) return;
  const cutoff = +$("cutoff").value;
  const selected = +$("budget").value;
  $("cutoff-label").textContent = cutoff;
  $("budget-label").textContent = capLabel(state.caps[selected]);

  const features = r.results.map((res, i) => isochrone(res.travelTimes[0], r.grid, cutoff, res.fareCap, i));
  map.getSource("selected").setData({ type: "FeatureCollection", features: [features[selected]] });
  const others = $("show-others").checked ? features.filter((_, i) => i !== selected) : [];
  map.getSource("budgets").setData({ type: "FeatureCollection", features: others });

  const areas = r.results.map((res) => areaReached(res.travelTimes[0], r.grid, cutoff));
  const largest = Math.max(...areas, 1);
  const tbody = $("stats").querySelector("tbody");
  tbody.innerHTML = "";
  areas.forEach((a, i) => {
    const tr = document.createElement("tr");
    if (i === selected) tr.className = "selected";
    tr.innerHTML = `<td>${capLabel(state.caps[i])}</td><td>${a.toLocaleString("en-GB", { maximumFractionDigits: 0 })} km²</td>`
      + `<td class="barcell"><div class="minibar" style="width:${(100 * a / largest).toFixed(1)}%"></div></td>`;
    tr.addEventListener("click", () => { $("budget").value = i; redraw(); });
    tbody.appendChild(tr);
  });
}

// Contours of travel time at the cutoff, from the grid of minutes (-1 where unreached), as a GeoJSON feature.
function isochrone (minutes, grid, cutoff, fareCap, index) {
  // d3-contour draws the area at or above a threshold, so negate the times; unreached cells get a very low value.
  const values = new Float64Array(minutes.length);
  for (let i = 0; i < minutes.length; i++) values[i] = minutes[i] < 0 ? -1e6 : -minutes[i];
  const [contour] = contours().size([grid.width, grid.height]).thresholds([-cutoff - 0.5])(values);
  const coordinates = contour.coordinates.map((polygon) => polygon.map((ring) =>
    ring.map(([x, y]) => [pixelToLon(grid.west + x, grid.zoom), pixelToLat(grid.north + y, grid.zoom)])));
  return { type: "Feature", geometry: { type: "MultiPolygon", coordinates },
    properties: { cutoffMinutes: cutoff, fareCap: fareCap ?? null, label: capLabel(fareCap), index } };
}

function areaReached (minutes, grid, cutoff) {
  const metresPerPixel = 40075016.686 / (256 * 2 ** grid.zoom);
  let km2 = 0;
  for (let y = 0; y < grid.height; y++) {
    const lat = pixelToLat(grid.north + y + 0.5, grid.zoom);
    const cell = (metresPerPixel * Math.cos(lat * Math.PI / 180)) ** 2 / 1e6;
    for (let x = 0; x < grid.width; x++) {
      const t = minutes[y * grid.width + x];
      if (t >= 0 && t <= cutoff) km2 += cell;
    }
  }
  return km2;
}

function showCell (lngLat) {
  const r = state.result;
  if (!r || state.running) return;
  const g = r.grid;
  const x = Math.floor(lonToPixel(lngLat.lng, g.zoom) - g.west);
  const y = Math.floor(latToPixel(lngLat.lat, g.zoom) - g.north);
  if (x < 0 || y < 0 || x >= g.width || y >= g.height) { popup.remove(); return; }
  const rows = r.results.map((res) => {
    const t = res.travelTimes[0][y * g.width + x];
    return `${capLabel(res.fareCap)}: ${t < 0 ? "not reached" : t + " min"}`;
  });
  popup.setLngLat(lngLat).setHTML(rows.join("<br>")).addTo(map);
}

$("download").addEventListener("click", () => {
  const r = state.result;
  if (!r) return;
  const cutoff = +$("cutoff").value;
  const features = r.results.map((res, i) => isochrone(res.travelTimes[0], r.grid, cutoff, res.fareCap, i));
  const collection = { type: "FeatureCollection", features,
    properties: { origin: state.origin, request: r.request, provenance: r.provenance } };
  const blob = new Blob([JSON.stringify(collection)], { type: "application/geo+json" });
  const a = document.createElement("a");
  a.href = URL.createObjectURL(blob);
  a.download = `isochrones_${r.city}_${cutoff}min.geojson`;
  a.click();
  URL.revokeObjectURL(a.href);
});

// ---------------------------------------------------------------- helpers

function capLabel (cap) {
  if (cap == null) return "Any fare (time only)";
  if (cap >= NO_LIMIT) return "No fare limit";
  return money(cap);
}
function money (minorUnits) {
  const currency = state.city?.currency || "EGP";
  const units = state.city?.fareUnitsPerCurrencyUnit || 100;
  const value = minorUnits / units;
  return `${currency} ${Number.isInteger(value) ? value : value.toFixed(2)}`;
}
function short (commit) { return commit ? commit.slice(0, 8) : "unknown"; }
function escapeHtml (s) { return s.replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c])); }
function showError (message) { $("error").textContent = message; $("error").hidden = false; }
function hideError () { $("error").hidden = true; }

const TILE = 256;
function pixelToLon (x, zoom) { return x / (TILE * 2 ** zoom) * 360 - 180; }
function pixelToLat (y, zoom) {
  const n = Math.PI - 2 * Math.PI * y / (TILE * 2 ** zoom);
  return 180 / Math.PI * Math.atan(Math.sinh(n));
}
function lonToPixel (lon, zoom) { return (lon + 180) / 360 * TILE * 2 ** zoom; }
function latToPixel (lat, zoom) {
  const r = lat * Math.PI / 180;
  return (1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * TILE * 2 ** zoom;
}
