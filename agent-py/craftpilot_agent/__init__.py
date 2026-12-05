"""CraftPilot research agent on LangGraph, running as an external worker of the Java runtime.

The Java runtime keeps everything that must not depend on this process: leases, budget, the model gateway, tool
execution (MCP, through ToolBroker) and the judgement of the final answer. This package only decides what to ask the
model next. See docs/architecture/external-worker-contract.md.
"""
