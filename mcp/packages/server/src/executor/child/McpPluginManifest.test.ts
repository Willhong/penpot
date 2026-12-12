import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { MCP_PLUGIN_MANIFEST } from "./McpPluginManifest";

// the frontend's registry of plugins, which defines what the MCP plugin gets in the browser
const REGISTER_CLJS = new URL("../../../../../../frontend/src/app/plugins/register.cljs", import.meta.url);

function cljsDef(name: string): string {
    const source = readFileSync(REGISTER_CLJS, "utf8");
    const match = source.match(new RegExp(`\\(def ${name}\\s+([^)]*)\\)`));
    assert.ok(match, `(def ${name} ...) not found in register.cljs`);
    return match[1];
}

describe("MCP_PLUGIN_MANIFEST", () => {
    it("grants the server executor the permissions the browser grants the MCP plugin", () => {
        const browser = [...cljsDef("mcp-permissions").matchAll(/"([^"]+)"/g)].map((m) => m[1]).sort();
        assert.ok(browser.includes("manage:teams"));
        assert.deepEqual([...MCP_PLUGIN_MANIFEST.permissions].sort(), browser);
    });

    it("uses the MCP plugin id of the browser", () => {
        assert.equal(`"${MCP_PLUGIN_MANIFEST.pluginId}"`, cljsDef("mcp-plugin-id").trim());
    });
});
