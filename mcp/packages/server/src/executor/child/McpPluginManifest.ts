/**
 * Manifest of the MCP plugin, whose identity and permissions the server-side executor takes over.
 *
 * The permissions are those the frontend grants the plugin (`mcp-permissions` in
 * `frontend/src/app/plugins/register.cljs`), not the shorter list of the plugin's own `manifest.json`: the
 * frontend installs the plugin with its own manifest, so code run in the browser may already list teams or
 * move files to the trash, and the same code must work on the server.
 */
export const MCP_PLUGIN_MANIFEST = {
    pluginId: "96dfa740-005d-8020-8007-55ede24a2bae",
    name: "Penpot MCP Plugin",
    host: "",
    code: "",
    version: 2 as const,
    scope: "global" as const,
    permissions: [
        "user:read",
        "content:read",
        "content:write",
        "library:read",
        "library:write",
        "comment:read",
        "comment:write",
        "allow:global",
        "allow:localstorage",
        "manage:projects",
        "manage:teams",
        "manage:delete",
    ],
};
