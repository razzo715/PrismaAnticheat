# Brand and channel sequences for the bench (bancoUnita)

Each `.txt` file is one join: the lines of the client's custom packets and a header with the expected
verdict. `./gradlew bancoUnita` replays them all with the rules of the shipped `config.yml` (section `client-brand`).

The sequences here are **rebuilt** from the known behaviour of the clients, not captured. As soon as you have real ones:

1. join with the client to test (directly and behind the proxy, if you have one);
2. copy that player's block from `plugins/PrismaAC/channels.log`, or the lines of
   `/prisma canali <player>` under "Sequenza" ("Sequence");
3. save a file here, with the header (`# client:`, `# atteso:` and, when needed, `# modcheck:`,
   `# uuid: bedrock`, `# floodgate: si|no|assente`, `# severo: si`);
4. replace the rebuilt sequence of the same client.

The header keys and values are read by the bench as they are (Italian): `# client:` is free text (the client's
description), `# atteso:` is the expected rule (`nessuno` = none), `# modcheck:` starts with `trovato`, `protezione`,
`bloccato` or `riciclato`, `# floodgate:` is `si` (yes), `no` or `assente` (missing), `# severo: si` turns on the weak
rules. A `# fonte:` line (source) is a note, not read.

Line format: `<phase> <channel> <content>`. The brand is the rest of the line, the registered channels are
separated by spaces, the other packets only say how many bytes (`(5 byte)`). `config fine` is the end of the
configuration; `decidi` marks the moment of the decision (the lines after it are "after the join").

Rules: vanillaWithChannels, modcheckMismatch, knownCheat, fakeBedrock (strong), noBrand, notAllowed (medium),
loaderWithoutChannels, changedMidGame (weak, only with `# severo: si`).
