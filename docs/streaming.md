# Streaming

Every `Agent` exposes `executeStream(...)` returning a `Flux<AgentEvent>`. `AgentGraph.invokeStream(...)` does the same for whole graphs.

## Subscribing

```java
graph.invokeStream(AgentContext.of("hello"))
    .subscribe(event -> {
        switch (event) {
            case AgentEvent.Token t          -> System.out.print(t.chunk());
            case AgentEvent.NodeTransition x -> System.out.println("\n--> " + x.to());
            case AgentEvent.ToolCallStart s  -> System.out.println("[tool] " + s.toolName());
            case AgentEvent.ToolCallEnd e    -> System.out.println("[done] " + e.record().name());
            case AgentEvent.Scoped s         -> System.out.println("[" + s.node() + "] " + s.event());
            case AgentEvent.Completed c      -> System.out.println("\n[graph done]");
        }
    });
```

## Event types

`AgentEvent` is a sealed interface with six cases:

| Event | When |
|---|---|
| `Token(chunk)` | Each token (or chunk) streamed by the underlying LLM |
| `ToolCallStart(name, args)` | A tool/function is about to execute |
| `ToolCallEnd(record)` | A tool/function returned a result |
| `NodeTransition(from, to)` | The graph moves from one node to the next |
| `Scoped(node, event)` | One of the events above, from a node running in a [parallel wave](parallel.md#streaming) |
| `Completed(result)` | Terminal event: carries the final `AgentResult` |

`Scoped` is new in 1.2.0. A `switch` that lists every case without a `default` needs a `Scoped` case, and code that only looks for `Token` events should unwrap `Scoped` to see the tokens of parallel branches.

## Use cases

- Server-Sent Events to a browser (see `agentflow4j-playground` for a working example).
- Live logging in CLI agents.
- Cancellation: dispose the `Disposable` returned by `subscribe` to stop the run.
