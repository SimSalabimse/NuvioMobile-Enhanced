# Guess export version 1

Settings › Advanced › Debug Logs › Export guess marks writes this file. It stays on the phone. Nothing in it is uploaded.

A later model trained on a Mac can replace the on-device one by importing a file in this same shape. Version 1 is the examples, not weights. The phone rebuilds its nearest-mean classifier from these rows.

## File

First line, exactly:

```
guess-export 1
```

Then one record per example, fields in this order, one per line, and a blank line after each record:

| Field | Meaning |
| --- | --- |
| `show` | Show id on this device |
| `episode` | Episode key on this device |
| `cutMs` | Cut length in milliseconds |
| `mark` | This mark's id. `content` is the unmarked stretch of a file you marked, not a public label |
| `type` | `intro`, `recap`, `outro`, `preview`, or `content` |
| `startMs` | Mark start. `0` on a content row |
| `endMs` | Mark end. `0` on a content row |
| `features` | Six numbers, four decimal places, comma separated |

The six features, each from 0 to 1, are the mean of the 100 ms fingerprint frames inside the mark:

1. Position in the file
2. How much each frame differs from the next, as a fraction of 32 bits
3. Fraction of frames that differ by more than a quarter
4. Fraction inside a stored silent range
5. Fraction inside a stored black-frame range, when the analysis already has one
6. Fraction in the first quarter of the file

There is no audio, no picture, no subtitle text, and no account id.

The on-device learner ignores a file whose first line is not `guess-export 1`.
