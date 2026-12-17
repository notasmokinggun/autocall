const { packager } = require("@electron/packager");
(async () => {
  for (const [platform, arch] of [["darwin","arm64"],["darwin","x64"],["win32","x64"]]) {
    const out = await packager({ dir: ".", out: "out", overwrite: true, platform, arch, icon: "icon", appBundleId: "in.riyadesk.console", appCategoryType: "public.app-category.business", name: "Riya Desk", executableName: platform==="win32" ? "RiyaDesk" : undefined, appCopyright: "Riya Desk", win32metadata: { CompanyName: "Riya Desk", ProductName: "Riya Desk", FileDescription: "Riya Desk Console" }, extendInfo: { NSMicrophoneUsageDescription: "Riya Desk uses the microphone for practice calls with your AI agent." }, ignore: [/^\/out/, /^\/pack\.cjs/, /^\/node_modules/, /\.ico$|\.png$/], prune: true });
    console.log(out);
  }
})().catch(e => { console.error(e); process.exit(1); });
