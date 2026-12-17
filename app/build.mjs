import { build } from "esbuild";
import fs from "fs";
const r = await build({ entryPoints: ["src/app.js"], bundle: true, minify: true, format: "iife", target: "es2020", write: false, platform: "browser" });
const js = r.outputFiles[0].text.replace(/<\/script/gi, "<\\/script");
const html = fs.readFileSync("src/shell.html", "utf8").replace("/*BUNDLE*/", () => js).replace("/*FONTS*/", () => fs.readFileSync("../fonts.css", "utf8"));
fs.mkdirSync("dist", { recursive: true });
fs.writeFileSync("dist/index.html", html);
console.log("built", (html.length/1024).toFixed(0), "KB");
