// Copyright (c) Waymesh contributors
// SPDX-License-Identifier: BSD-3-Clause

// Run from the repository root. See README.md for inputs and dependencies.
const fs = require("node:fs");
const path = require("node:path");
const { Resvg } = require("@resvg/resvg-js");
const res = "android/src/main/res";
const listing = "metadata/en-US/images";
const source = fs
  .readFileSync("docs/brand/mark.svg", "utf8")
  .match(/<path[^]+(?=<\/svg>)/)[0]
  .trim();
const mint = "#a4f5ca",
  lime = "#deff87",
  pine = "#073f37",
  chalk = "#f6f7f3";
const light = source.replaceAll("#00694f", mint).replaceAll("#008177", lime);
function svg(w, h, body) {
  return `<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" width="${w}" height="${h}" viewBox="0 0 ${w} ${h}">${body}</svg>`;
}
function save(file, data) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, data);
}
function png(xml, width) {
  const options = {
    font: { defaultFontFamily: "Helvetica Neue", loadSystemFonts: true },
  };
  if (width) options.fitTo = { mode: "width", value: width };
  return new Resvg(xml, options).render().asPng();
}
function group(x, y, s, body) {
  return `<g transform="translate(${x} ${y}) scale(${s})">${body}</g>`;
}
function rect(w, h, fill, r = 0, x = 0, y = 0) {
  return `<rect width="${w}" height="${h}" x="${x}" y="${y}" rx="${r}" fill="${fill}"/>`;
}
function text(
  x,
  y,
  size,
  label,
  color = chalk,
  weight = 400,
  spacing = -0.035,
) {
  return `<text x="${x}" y="${y}" font-family="Helvetica Neue,Arial,sans-serif" font-weight="${weight}" font-size="${size}" letter-spacing="${size * spacing}" fill="${color}">${label}</text>`;
}
function name(x, y, size, reverse = true) {
  return group(
    x,
    y,
    size / 100,
    (reverse ? light : source).replace(/^/, '<g transform="scale(1.48)">') +
      "</g>" +
      text(117, 84, 95, "Waymesh", reverse ? chalk : pine, 500, -0.05),
  );
}
function icon(r) {
  return svg(
    512,
    512,
    rect(512, 512, pine, r) + group(56, 56, 400 / 66, light),
  );
}
// SVG and VectorDrawable share path syntax. Export both layers from the
// master so small marks, the spotlight in the app, and the launcher agree.
function androidMark() {
  const paths = Array.from(source.matchAll(/\sd="([^"]+)"/g), (match) =>
    match[1].trim().replace(/\s+/g, " "),
  );
  if (paths.length !== 2) throw Error("Expected Earth and satellite paths");
  const [earth, satellite] = paths;
  const layer = (d, paint = "#FFFFFF") =>
    `<path android:fillColor="${paint}" android:fillType="evenOdd" android:pathData="${d}" />`;
  function vector(file, body, launcher = false) {
    const size = launcher ? 108 : 24;
    const viewport = launcher ? 108 : 66;
    save(
      res + "/drawable/" + file + ".xml",
      `<!-- Generated from docs/brand/mark.svg by render.cjs. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="${size}dp" android:height="${size}dp"
    android:viewportWidth="${viewport}" android:viewportHeight="${viewport}">
    ${body}
</vector>
`,
    );
  }
  vector("waymesh_earth", layer(earth));
  vector("waymesh_satellite", layer(satellite));
  // The unbroken white silhouette is also the status and Quick Settings mask.
  vector("waymesh_mark", layer(earth) + "\n    " + layer(satellite));
  vector(
    "ic_notification_disabled",
    `<group>
        <clip-path android:pathData="M0 10 L56 66 H0 Z M10 0 H66 V56 Z" />
        ${layer(earth)}
        ${layer(satellite)}
    </group>
    <path android:strokeColor="#FFFFFF" android:strokeWidth="5" android:strokeLineCap="round"
        android:pathData="M8 8 L58 58" />`,
  );
  // 60 units at 0.85 = 51dp, centered in Android's 66dp safe circle.
  function foreground(file, planet, point) {
    vector(
      file,
      `<group android:pivotX="33" android:pivotY="33"
        android:scaleX="0.85" android:scaleY="0.85"
        android:translateX="21" android:translateY="21">
        ${layer(earth, planet)}
        ${layer(satellite, point)}
    </group>`,
      true,
    );
  }
  foreground("ic_launcher_foreground", mint, lime);
  foreground(
    "waymesh_splash",
    "@color/splash_earth",
    "@color/splash_satellite",
  );
}
if (process.argv[2] === "--android") {
  androidMark();
  const storeIcon = png(icon(0));
  save("android/src/main/ic_launcher-playstore.png", storeIcon);
  save(listing + "/icon.png", storeIcon);
  save(
    res + "/drawable-nodpi/tv_banner.png",
    png(svg(320, 180, rect(320, 180, pine) + name(28, 66, 50))),
  );
}
const input = process.argv[2];
if (!input)
  throw Error(
    "Provide the folder containing Waymesh-*.png and Waymesh-Android.mp4",
  );
const output = path.join(input, "Waymesh-Press-Kit");
const emit = (file, data) => save(path.join(output, file), data);
function pair(stem, xml, width) {
  emit(stem + ".svg", xml);
  const data = png(xml, width);
  emit(stem + ".png", data);
  return data;
}
const dots = fs.readFileSync("docs/brand/globe.bin");
const moving = input === "--readme";
const motion = `
<style>
  .packet { stroke: #deff87; stroke-width: 9; stroke-dasharray: 4 120;
    stroke-linecap: round; fill: none; stroke-dashoffset: 6; }
  .pulse { fill: none; stroke: #b6ffda; opacity: 0; stroke-width: 3; }
  @media (prefers-reduced-motion: no-preference) {
    .packet { animation: travel 4s infinite ease-in-out; }
    .pulse { animation: ripple 4s infinite ease-out; }
  }
  @keyframes travel {
    0% { stroke-dashoffset: 6; }
    56%, 100% { stroke-dashoffset: -106; }
  }
  @keyframes ripple {
    0%, 45% { opacity: 0; transform: scale(1); }
    54% { opacity: .8; }
    86%, 100% { opacity: 0; transform: scale(2.7); }
  }
</style>`;
const delay = (i) => `style="animation-delay:-${(i * 1.1 + 0.6).toFixed(1)}s"`;

function globe(x, y, size) {
  let offset = 0,
    body = "";
  function read() {
    const v = dots.readUInt16BE(offset);
    offset += 2;
    return v;
  }
  for (let batch = 0; batch < 8; batch++) {
    const n = read(),
      r = (batch < 4 ? 2.875 : 5.75) * (0.58 + 0.14 * (batch % 4));
    body +=
      '<g fill="#b9f4d8" opacity="' +
      [0.24, 0.22, 0.2, 0.16, 0.52, 0.62, 0.72, 0.82][batch] +
      '">';
    if (moving) {
      let marks = "";
      for (let i = 0; i < n; i++)
        marks += `M${(read() / 32).toFixed(1)} ${(read() / 32).toFixed(1)}h.01`;
      body += `<path d="${marks}" stroke="#b9f4d8" stroke-linecap="round" stroke-width="${(r * 2).toFixed(2)}"/>`;
    } else for (let i = 0; i < n; i++)
      body +=
        '<circle cx="' +
        (read() / 32).toFixed(1) +
        '" cy="' +
        (read() / 32).toFixed(1) +
        '" r="' +
        r.toFixed(2) +
        '"/>';
    body += "</g>";
  }
  const points = [
    [170, 310],
    [730, 190],
    [810, 698],
    [349, 830],
  ];
  const routes = [
    "M498 497 Q398 264 170 310",
    "M498 497 Q513 216 730 190",
    "M498 497 Q771 437 810 698",
    "M498 497 Q286 518 349 830",
  ];
  body += routes
    .map(
      (d) =>
        '<path fill="none" stroke="#052f28" stroke-width="10" d="' +
        d +
        '"/><path fill="none" stroke="#a4f5ca" stroke-width="4" d="' +
        d +
        '"/>',
    )
    .join("");
  if (moving) {
    routes.forEach((d, i) => {
      body += `<path class="packet" pathLength="100" d="${d}" ${delay(i)}/>`;
      body += group(...points[i], 1, `<circle class="pulse" r="20" ${delay(i)}/>`);
    });
  }
  for (const [a, b] of [...points, [498, 497]]) {
    const r = a === 498 ? 35 : 18;
    body += group(
      a,
      b,
      1,
      '<circle r="' +
        (r + 14) +
        '" fill="#6efcbb" opacity=".23"/><circle r="' +
        r +
        '" stroke="#bafbd5" stroke-width="5" fill="#093a32"/><circle r="' +
        r * 0.53 +
        '" fill="#a4f5ca"/>',
    );
  }
  return group(x, y, size / 1000, body);
}
const backdrop = (w, h) =>
  '<defs><radialGradient id="sky" cx="76%" cy="35%" r="80%"><stop stop-color="#0d5346"/><stop offset="1" stop-color="#082c28"/></radialGradient></defs>' +
  rect(w, h, "url(#sky)");
function landscape(w, h, subtitle) {
  return svg(
    w,
    h,
    (moving ? motion : "") +
      backdrop(w, h) +
      globe(0.555 * w, (h - w * 0.419) / 2, 0.419 * w) +
      name(0.061 * w, h * 0.5 - w * 0.07, w * 0.086) +
      text(
        0.065 * w,
        h * 0.5 + 0.068 * w,
        0.029 * w,
        subtitle,
        "#c7e3d6",
        400,
        -0.022,
      ),
  );
}
if (moving) {
  save("docs/images/network.svg", landscape(1600, 536, "Your devices, one network."));
  process.exit(0);
}
save(
  "docs/images/waymesh.png",
  png(landscape(1600, 536, "Your devices, one network.")),
);
if (input === "--android") {
  save(
    listing + "/featureGraphic.png",
    png(landscape(1024, 500, "Your devices, one network.")),
  );
  process.exit(0);
}
pair("Social/Repository", landscape(1280, 640, "Your devices, one network."));
pair(
  "Social/Link-preview",
  landscape(1200, 630, "A Tailscale client for Android."),
);
save(
  listing + "/featureGraphic.png",
  pair("Store/Feature", landscape(1024, 500, "Your devices, one network.")),
);
save(listing + "/icon.png", pair("Store/Icon", icon(0)));
pair("Brand/App-icon", icon(114), 1024);
pair("Brand/Mark", svg(66, 66, source), 1024);
pair("Brand/Mark-light", svg(66, 66, light), 1024);
for (const reverse of [false, true])
  pair(
    "Brand/Wordmark" + (reverse ? "-light" : ""),
    svg(530, 115, name(3, 0, 100, reverse)),
    1590,
  );
const screens = [
  "light",
  "dark",
  "device",
  "ping",
  "places",
  "rule",
  "settings",
  "appearance",
];
const screen = (id) =>
  fs.readFileSync(path.join(input, "Waymesh-" + id + ".png"));
for (const [i, id] of screens.entries()) {
  emit("Screens/" + id + ".png", screen(id));
  if (i < 6)
    save(listing + "/phoneScreenshots/" + (i + 1) + ".png", screen(id));
}
function phone(id, x, y, w) {
  const img =
    '<image width="1080" height="2400" xlink:href="data:image/png;base64,' +
    screen(id).toString("base64") +
    '"/>';
  return group(
    x,
    y,
    w / 1080,
    rect(1132, 2452, "#0b1412", 132, -26, -26) +
      '<clipPath id="' +
      id +
      '">' +
      rect(1080, 2400, "white", 108) +
      '</clipPath><g clip-path="url(#' +
      id +
      ')">' +
      img +
      "</g>",
  );
}
pair(
  "Social/Square",
  svg(
    1080,
    1080,
    backdrop(1080, 1080) +
      globe(526, -110, 762) +
      name(78, 83, 78) +
      text(74, 759, 103, "Your devices,") +
      text(74, 868, 103, "one network.", mint) +
      text(79, 980, 38, "A Tailscale client for Android.", "#c7e3d6"),
  ),
);
function portrait(id, title, subtitle, dark) {
  const paper = dark ? "#0b302b" : "#e5eee7",
    ink = dark ? chalk : pine;
  return svg(
    1080,
    1350,
    rect(1080, 1350, paper) +
      name(69, 63, 59, dark) +
      text(64, 253, 86, title, ink, 500) +
      text(68, 332, 39, subtitle, dark ? "#bbe2d3" : "#376558", 400, -0.02) +
      phone(id, 170, 440, 740),
  );
}
pair(
  "Social/01-Network",
  portrait(
    "light",
    "See your network.",
    "Find a device by name, DNS name or IP.",
    false,
  ),
);
pair(
  "Social/02-After-dark",
  portrait(
    "dark",
    "After dark.",
    "Choose light, dark or your system theme.",
    true,
  ),
);
pair(
  "Social/03-Devices",
  portrait(
    "device",
    "One tap closer.",
    "Ping a device or send it a file.",
    false,
  ),
);
pair(
  "Social/04-Ping",
  svg(
    1080,
    1350,
    rect(1080, 1350, "#0b302b") +
      phone("ping", 156, -440, 768) +
      rect(1080, 396, "#0b302b") +
      name(69, 63, 59) +
      text(64, 253, 86, "Check the route.", chalk, 500) +
      text(68, 332, 39, "See latency and how you’re connected.", "#bbe2d3"),
  ),
);
pair(
  "Social/Story",
  svg(
    1080,
    1920,
    backdrop(1080, 1920) +
      name(340, 170, 78) +
      text(99, 386, 87, "Your devices, one mesh.", chalk, 500, -0.05) +
      phone("light", 257, 497, 566),
  ),
);
emit(
  "Waymesh-Android.mp4",
  fs.readFileSync(path.join(input, "Waymesh-Android.mp4")),
);
for (const name of ["title", "short_description", "full_description"])
  emit(
    "Store/" + name + ".txt",
    fs.readFileSync("metadata/en-US/" + name + ".txt"),
  );
emit("Press-notes.md", fs.readFileSync("docs/brand/press.md"));
emit("LICENSE", fs.readFileSync("LICENSE"));
