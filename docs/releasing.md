# Releasing

Releases go to Maven Central as `io.github.gijzelaerr:s7`, published by
`.github/workflows/release.yml` when a GitHub release is published.

## One-time setup

1. Sign in to the [Central Portal](https://central.sonatype.com) with the GitHub account
   `gijzelaerr`. The namespace `io.github.gijzelaerr` is then verified automatically.
2. Generate a user token (Account > Generate User Token).
3. Create a GPG key for signing, publish its public key to a key server
   (`gpg --keyserver keyserver.ubuntu.com --send-keys <id>`), and export the private key
   (`gpg --armor --export-secret-keys <id>`).
4. In the repository settings, create the environment `maven-central` (optionally with required
   reviewers) and add these secrets to it:

   | Secret | Value |
   | --- | --- |
   | `MAVEN_CENTRAL_USERNAME` | the token's user name |
   | `MAVEN_CENTRAL_PASSWORD` | the token's password |
   | `GPG_PRIVATE_KEY` | the armored private key |
   | `GPG_PASSPHRASE` | its passphrase (leave it out for a key without one) |

## Each release

1. Set `<version>` in `pom.xml` to the release version in a pull request and merge it.
2. Publish a GitHub release whose tag is `v` plus that version, for example `v0.1.0`, with the
   release notes.
3. The workflow checks the tag, runs the tests against the python-snap7 emulator, signs the jars and uploads
   them; it waits until Central reports them published. They appear on
   [search.maven.org](https://central.sonatype.com/artifact/io.github.gijzelaerr/s7)
   shortly after, and the Javadoc on javadoc.io.
4. Move `<version>` to the next `-SNAPSHOT`.

To check the signed bundle locally without uploading:
`mvn -Prelease verify` (needs your GPG key).
