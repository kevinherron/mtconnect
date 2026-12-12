# Controlled mill

Use this loopback MTConnect 2.0 fixture to step through conditions, counter
resets and time series. The HTTP source needs only Python 3.11 or later and
a free port 15003. Run all commands from the checkout root.

## Start the mill

Start the [HTTP source](agent.py) in one terminal. The [Java client example](../../docs/client.md)
can read it directly.

```sh
python3 interop/mill/agent.py serve
```

The source stays at `ready` until you [advance it](#step-through-the-fixture-manually).
It serves a fixed cutting tool and unfiltered XML responses. It does not
implement multipart streaming.

## Step through the fixture manually

For manual checks, run `python3 interop/mill/agent.py warning`, then replace
`warning` with each following step. Each state persists until the next command.

| Command | XML sequence | Expected result |
| --- | --- | --- |
| `ready` | 1–11 | Start a new instance at any time. Count 148, temperature 42.75 °C, no active conditions. |
| `warning` | 12 | T01 warning on SystemCondition, severity 500. |
| `fault` | 13–14 | F02 fault, severity 1000. T01 remains active. A message requests inspection. |
| `clear` | 15 | One codeless Normal clears both conditions with distinct, stable ConditionIds. |
| `reset` | 16 | PartCount returns to zero with SHIFT reason 7 and the SemanticsChanged bit. |
| `series` | 17 | One 100 Hz observation yields three points 10 ms apart, ending at 43.5 °C. |

After a manual run or interrupted capture, use `python3 interop/mill/agent.py ready`.
The changing instance identifier lets the server resynchronize after sequence numbers restart.

Stop the HTTP source with Ctrl+C.
