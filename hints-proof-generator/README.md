# hinTS proof generator

`tss` is a command-line tool that generates **hinTS signatures and block state proofs** for tests of a verifier
(an EVM contract, a relay, or other software). The tool calls the hinTS library of the consensus node and builds
state proofs in the format that the consensus node emits.

```bash
tss init   --nodes 4
tss rotate --nodes 7
tss sign   --message deadbeef
```

> **Test keys only.** The key of each node comes from its node id, and the secret of the hinTS setup comes from
> public values. The roster directory holds everything that is necessary to sign. Never use these rosters on a
> real network.
>
> **hinTS only, no WRAPS.** The tool writes a signature as `hintsVK ‖ hintsSig` (2,344 bytes). The signature
> has no WRAPS proof, so nothing links the key of one roster to the key of the roster before it.

## Build and run

The tool needs JDK 25.

```bash
./gradlew :hints-proof-generator:installDist
alias tss=$PWD/hints-proof-generator/build/install/tss/bin/tss
tss version
```

You can also run one command through Gradle. Give absolute paths for each path option (`--out`, `--roster`, `--from`,
`--proof`), because Gradle runs the tool from the module directory.

```bash
./gradlew :hints-proof-generator:run --args="version"
```

## Quick start

All commands use the roster directory `./tss-roster` by default.

```bash
tss init --nodes 4                         # genesis roster
tss sign --message deadbeef                # sign bytes; "verified": true
tss sign --message deadbeef --signers 0,1  # 2 of 4 = exactly half; "verified": false
tss rotate --nodes 7                       # new roster, in place
tss state-proof --leaf 0a0b0c0d --out sp   # signed state proof: sp.bin + sp.json
tss block-proof --indirect 3 --out bp      # block N proven by the signature on block N+3
tss verify-proof --proof sp.bin            # recompute the root, check the signature
# blockRootHash=63dc6529...
# VALID
```

The keys are deterministic. The same `--nodes` and `--weights` always give the same keys. Each run of
`state-proof` or `block-proof` gives a different proof, because the tool uses random hashes and the current time.
Use `--out DIR` and `--roster DIR` to keep more than one roster.

## Commands

|                                           Command                                           |                                                                                                                  Function                                                                                                                  |
|---------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `init --nodes N [--weights w1,...] [--out DIR]`                                             | Genesis roster (generation 0): hinTS keys and verification key. Maximum 63 nodes. `--weights` has one entry for each node, and each entry is greater than 0. The default weight is 100. The command accepts `--hints-only` and ignores it. |
| `rotate --nodes M [--weights ...] [--from DIR] [--out DIR]`                                 | Next roster. Maximum 63 nodes. Each rotation adds 1 to the generation. Keeps the first `M` node ids of the old roster and adds new ids. Without `--weights`, each node gets the weight 100. Writes to `--from` unless `--out` is given.    |
| `sign --message HEX [--signers i,j] [--roster DIR] [--out F.json]`                          | Signature over bytes. `--signers` takes roster positions (from 0) and can make a signature below the threshold. `--message` must not be empty. `--signers` has no duplicates. Without `--out`, the command prints the full JSON.           |
| `state-proof --leaf HEX --out F [--state-depth D] [--digest sha256\|sha384] [--roster DIR]` | Directly signed proof of a state item. `--state-depth` is from 0 to 64 and sets the depth of the synthetic state tree (default 6).                                                                                                         |
| `block-proof --indirect K --out F [--digest ...] [--roster DIR]`                            | Indirect proof of a block root, signed only by the block `K` blocks later. `K` is from 1 to 1000.                                                                                                                                          |
| `verify --message HEX --signature HEX [--hints-vk HEX \| --roster DIR]`                     | `--signature` is the 2,344-byte `hintsVK ‖ hintsSig`. Prints `VALID` or `INVALID`. Give only one of `--hints-vk` and `--roster`.                                                                                                           |
| `verify-proof --proof F.bin [--digest ...] [--hints-vk HEX \| --roster DIR]`                | Recomputes the block root from the proof, then verifies the signature. Prints the block root, then `VALID` or `INVALID`. Give only one of `--hints-vk` and `--roster`.                                                                     |
| `version`                                                                                   | The versions of the hinTS library and of the consensus node.                                                                                                                                                                               |

Exit codes: 0 for success, `VALID` or help, 1 for an error or `INVALID`, 2 for an unknown command. Errors go to
standard error. `tss help` prints the usage text.

When `sign`, `state-proof` or `block-proof` writes a file, it prints a short form of the JSON. The short form
shows each long hex value as a byte count.

**Trust anchor.** Verification trusts a hinTS verification key: `--hints-vk`, or the key of the roster by default.
A rotation to other node ids or weights changes the key. Then a proof signed by generation 1 is `INVALID` against
the key of generation 0. A rotation to the same node ids and weights keeps the key.

`VALID` from `verify-proof` means that the paths reduce to a block root that the trusted key signed. The command
does not check which leaf, or which position in the tree, the proof is for.

`--digest` defaults to `sha256`.

## Output

`*.bin` is a protobuf-encoded `com.hedera.hapi.block.stream.StateProof`
([state_proof.proto](../hapi/hedera-protobuf-java-api/src/main/proto/block/stream/state_proof.proto)).
Its `signed_block_proof.block_signature` is the 2,344-byte signature.

`*.json` has the same data as hex, plus the inputs and the expected results:

|                             Field                             |                                               Meaning                                               |
|---------------------------------------------------------------|-----------------------------------------------------------------------------------------------------|
| `mode`                                                        | `hints-only`                                                                                        |
| `cryptoVersion`                                               | The version of the hinTS library. Generate the JSON files again when it changes.                    |
| `rosterGeneration`                                            | The generation of the roster that signed                                                            |
| `message`                                                     | The signed bytes. For a proof, this is the root of the signed block.                                |
| `signature`                                                   | 2,344 bytes = `hintsVerificationKey (1096) ‖ hintsSignature (1248)`                                 |
| `hintsVerificationKey`, `hintsSignature`                      | The two parts of `signature`. The key is what a verifier trusts.                                    |
| `evm`                                                         | The key and the signature re-encoded for the EIP-2537 precompiles, field by field.                  |
| `signers`                                                     | (`sign`) `all`, or the roster positions that signed                                                 |
| `kind`                                                        | (`state-proof`, `block-proof`) `direct-state-item` or `indirect-block`                              |
| `digest`                                                      | (`state-proof`, `block-proof`) `SHA_256` or `SHA_384`                                               |
| `blockRootHash`, `stateRootHash`, `stateItemLeaf`             | (`state-proof`) The signed block root, the state root, and the proven leaf                          |
| `rootMatchesCnStateProofVerifier`                             | (`state-proof`) `true`: the `StateProofVerifier` of the consensus node computes the same block root |
| `provenBlockRootHash`, `signedBlockRootHash`, `indirectDepth` | (`block-proof`) The proven block, the later block that was signed, and `K`                          |
| `stateProof`                                                  | (`state-proof`, `block-proof`) The same bytes as the `.bin` file                                    |
| `verified`                                                    | The result of the check that the tool does before it writes the JSON                                |

### The `evm` object

The hex values in the `evm` object have a `0x` prefix. The other hex values in the JSON do not.

|                       Field                        |                                             Meaning                                             |
|----------------------------------------------------|-------------------------------------------------------------------------------------------------|
| `message`                                          | The signed bytes                                                                                |
| `thresholdNumerator`, `thresholdDenominator`       | The threshold that the `verified` field uses: 1 and 2                                           |
| `hashToG2Dst`                                      | The domain separation tag of the hash to G2                                                     |
| `vk.n`, `vk.totalWeight`                           | The hinTS domain size (a power of two, greater than the node count) and the total roster weight |
| `vk.g0`, `vk.h0`, `vk.h1`                          | CRS points `[1]₁`, `[1]₂`, `[τ]₂`                                                               |
| `vk.lNMinus1Com`, `vk.wCom`, `vk.skCom`, `vk.zCom` | Commitments to `L_{n-1}`, the weights, the keys, and `Z(x) = xⁿ - 1`                            |
| `sig.aggPk`, `sig.aggWeight`, `sig.aggSig`         | Aggregate public key (G1), claimed signer weight, aggregate BLS signature (G2)                  |
| `sig.bCom` … `sig.qMrgCom`                         | Polynomial commitments (G1)                                                                     |
| `sig.openingR`, `sig.openingRDivOmega`             | KZG opening proofs (G1)                                                                         |
| `sig.parsumR` … `sig.qMrgR`                        | Claimed evaluations (Fr)                                                                        |

G1 is 128 bytes and G2 is 256 bytes, as EIP-2537 takes them (Fp padded to 64 bytes, Fp2 as `c0 ‖ c1`, all zeros
for infinity). Scalars are 32-byte big-endian integers. The tool compares each point that is not infinity with the
result of `decompressG1ToEip2537` / `decompressG2ToEip2537` of the hinTS library before it writes the JSON.

The raw `hintsVerificationKey` and `hintsSignature` are arkworks uncompressed bytes: uncompressed points with Fp2
as `c1 ‖ c0`, and little-endian scalars. The field order is the order of the table.

## How to verify a proof

A proof check has two independent steps. The signature covers the block root hash and not the Merkle paths.

### Step 1: recompute the block root from `StateProof.paths`

Hash rules (`H` is SHA-256 for `--digest sha256`):

|                             Node                              |           Hash           |
|---------------------------------------------------------------|--------------------------|
| Leaf (`state_item_leaf`, `timestamp_leaf`, `block_item_leaf`) | `H(0x00 ‖ leafBytes)`    |
| Internal node with two children                               | `H(0x02 ‖ left ‖ right)` |
| Internal node with one child                                  | `H(0x01 ‖ child)`        |
| `MerklePath.hash` set                                         | Use it as it is          |

To walk a path, start from the leaf hash (or `hash`). For each `SiblingNode`, `is_left = true` gives
`H(0x02 ‖ sibling ‖ current)`, and `is_left = false` gives `H(0x02 ‖ current ‖ sibling)`. An empty sibling hash
means a level with one child. Apply `H(0x01 ‖ current)`.

To combine paths, `next_path_index` points to the parent path, and `0xFFFFFFFF` marks the root. A parent path
with no leaf and no hash joins the results of its children in list order. Then it applies its own siblings.

The tool emits two shapes:

- **Direct state proof** (`state-proof`): one path. It starts at the state leaf and uses the siblings of the state
  tree. Next come 4 block siblings. The last sibling is the hash of the block timestamp leaf, on the left.
- **Indirect block proof** (`block-proof`): three paths.
  - Path 0 is the `timestamp_leaf` of the signed block, and it points to path 2.
  - Path 1 starts from the root `hash` of the proven block and goes through each later block. It points to
    path 2. Each block in between gives 4 siblings plus its timestamp as a left sibling. The signed block gives
    4 siblings.
  - Path 2 is the root: `H(0x02 ‖ path0 ‖ path1)`.

Block layout: `blockRoot = H(0x02 ‖ H(0x00 ‖ Timestamp proto bytes) ‖ R)`, where `R` is a perfect binary tree
over 16 subtree roots. Subtrees are numbered from 1. Subtree 1 is the root of the previous block. Subtree 3 is the
state root at the start of the block. Subtrees 8 to 16 are `H(0x00)`.

### Step 2: verify the hinTS signature over that root

Split `signature` into `vk` (the first 1,096 bytes) and `hintsSig` (the next 1,248 bytes). Then:

1. Make sure that `vk` is the key that you trust.
2. Make sure that `hintsSig` is a valid hinTS aggregate signature on the block root under `vk`. The signers must
   hold **more than 1/2** of the roster weight. The reference is
   `HintsLibraryBridge.verifyAggregate(hintsSig, blockRoot, vk)`.

## Limits

- **Blocks are synthetic.** The proof structure and the hash rules are those of the consensus node. Subtrees 1
  and 3 hold the root of the previous block and the state root. Subtrees 2, 4, 5, 6 and 7 are random. Subtrees 8
  to 16 are `H(0x00)`.
- **The tool generates a new hinTS setup for each roster.** The setup does not come from a network ceremony. A
  verifier trusts only `vk`, so the setup does not change the verifier check.
- **`StateProofVerifier` does not handle `timestamp_leaf` paths.** So `verify-proof` uses the reference verifier
  of this tool, which obeys the rules of step 1. `state-proof` also compares its block root with the result of
  `StateProofVerifier`.
- **A roster belongs to one version of the hinTS library.** The commands `rotate`, `sign`, `state-proof`
  and `block-proof` refuse a roster that a different version made. Run `tss init` again.
