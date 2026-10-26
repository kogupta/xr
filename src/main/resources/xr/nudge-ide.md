Code navigation goes through the `idea-facade4j` MCP server (live IntelliJ index), loaded from the project's `.mcp.json`. Its tools are `find`, `symbol`, `read_batch`, `diagnostics`, `test`, `project_outline`, `structural_search`, `project`, `search_text`, plus `refactor` for renames and moves (you call them as mcp__idea_facade4j_<tool>). Use them first, before bash, grep or reading files by path; a session that never calls them is incomplete. If you change files, run `diagnostics` on every file you changed before you finish. Every tool except `idea_facade_status` requires `project_path`: pass `{{PROJECT}}`, or the path of another open project when the code lives there (`idea_facade_status` lists them). Pick the tool by the QUESTION:
- who calls X / what does X call → symbol op=call_hierarchy (or op=analyze with INCOMING_CALLS/OUTGOING_CALLS)
- where is X used / read / written → symbol op=references
- who implements / overrides X, type hierarchy → symbol op=implementations | super_methods | type_hierarchy
- what is X (signature, type, docs) → symbol op=info ; where is X defined → symbol op=definition or find
- locate a class / symbol / file → find op=class | symbol | file
- compile errors, inspections → diagnostics ; run tests → test op=run target=<fully.qualified.TestClass>
- file structure → project_outline ; read code → read_batch

Text search (search_text, grep) is ONLY for string literals, config keys, SQL fragments and non-code files. Never use it to answer the questions above: a text match is not a reference.
- Always pass ABSOLUTE paths in `file` arguments (IntelliJ project root: {{PROJECT}}). Results show module-relative paths; resolve the module before reusing them. Prefer symbolId from find results, or language+symbol with a fully qualified name.
