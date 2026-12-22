import { Fragment } from "react";
import { Link } from "@heroui/react/link";

import type { InlineToken } from "./content/inline";

export function InlineContent({ tokens }: { tokens: readonly InlineToken[] }) {
  return (
    <>
      {tokens.map((token, index) => (
        <Fragment key={index}>
          {typeof token === "string" ? (
            token
          ) : "code" in token ? (
            <code className="store-inline-code">{token.code}</code>
          ) : (
            <Link className="decoration-control-border underline underline-offset-4 hover:decoration-current" href={token.href}>{token.label}</Link>
          )}
        </Fragment>
      ))}
    </>
  );
}
