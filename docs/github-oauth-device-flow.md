# GitHub OAuth Device Flow

Aperio supports two GitHub connection methods:

- OAuth Device Flow: recommended for normal setup. It opens GitHub's official verification page and stores the resulting access token through the existing encrypted account store.
- Fine-grained personal access token: retained as a manual fallback and for users who need repository-level permission restrictions.

## One-time OAuth App setup

1. Open GitHub Settings → Developer settings → OAuth Apps → New OAuth App.
2. Set the application name to `AperioLite`.
3. Set Homepage URL to the AperioLite repository URL.
4. Set Authorization callback URL to `https://github.com`. Device Flow does not use this callback; GitHub's OAuth App form still asks for a callback URL.
5. Create the OAuth App and copy its **Client ID** (not a client secret).
6. Open the OAuth App's settings and enable **Device Flow**.
7. In Aperio, open Settings → Account → GitHub one-click authorization, paste the Client ID, and start authorization.
8. Open the verification page shown in Aperio, enter the one-time code, and approve the requested access. Aperio polls GitHub and saves the connected account automatically.

The Android app is a public OAuth client: it must not contain or request an OAuth client secret. The Client ID is public configuration, not a credential. Device codes are temporary and kept only in memory. The access token is stored using the existing Store/Keystore encryption path and is never written to application logs.

## Requested scopes

The current flow requests `read:user` and `repo`. The first reads the authenticated GitHub login; `repo` supports existing private-repository backup and restore. GitHub's OAuth `repo` scope is broad across repositories. If narrower repository permissions are required, use the retained fine-grained PAT path and grant only the target repository's Contents read/write and Metadata read permissions.

## Compatibility and recovery

- Existing saved PATs are not deleted or migrated by adding OAuth.
- OAuth authorization replaces the GitHub credential only after GitHub returns a token, the account lookup succeeds, and encrypted storage reports success.
- If authorization is cancelled, expires, or fails, the previous saved credential remains intact.
- Clearing the GitHub account still uses the existing account-clear action.
- Revoking OAuth access can also be done from GitHub Settings → Applications → Authorized OAuth Apps.
