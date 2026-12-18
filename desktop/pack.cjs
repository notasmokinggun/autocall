const { packager } = require("@electron/packager");
(async () => {
  for (const [platform, arch] of [["darwin","arm64"],["darwin","x64"],["win32","x64"]]) {
    const out = await packager({ dir: ".", out: "out", overwrite: true, platform, arch, icon: "icon", appBundleId: "com.autocall.desktop", appCategoryType: "public.app-category.business", name: "Autocall", executableName: platform==="win32" ? "Autocall" : undefined, appCopyright: "Autocall", win32metadata: { CompanyName: "Autocall", ProductName: "Autocall", FileDescription: "Autocall Business" }, extendInfo: { NSMicrophoneUsageDescription: "Autocall uses the microphone for practice calls with your AI agent." }, ignore: [/^\/out/, /^\/pack\.cjs/, /^\/node_modules/, /\.ico$|\.png$/], prune: true });
    console.log(out);
  }
})().catch(e => { console.error(e); process.exit(1); });
