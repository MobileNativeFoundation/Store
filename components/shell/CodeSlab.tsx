import { CodeBlock } from "@heroui-pro/react/code-block";

import { CopyCodeButton } from "@/components/shell/CopyCodeButton";
import { highlightCode } from "@/lib/shiki";

export type CodeSlabProps = {
  code: string;
  lang: string;
  title: string;
};

export async function CodeSlab({ code, lang, title }: CodeSlabProps) {
  const highlightedCode = await highlightCode(code, lang);

  return (
    <CodeBlock className="store-m-code store-m-code-slab" data-code-theme="dark">
      <CodeBlock.Header className="store-m-code-header">
        <span className="store-m-code-title min-w-0 flex-1 truncate">{title}</span>
        <span className="text-store-code-comment text-xs">{lang}</span>
        <CopyCodeButton code={code} />
      </CodeBlock.Header>
      <div
        className="[&_.shiki]:m-0 [&_.shiki]:overflow-x-auto [&_.shiki]:bg-transparent [&_.shiki]:p-4 [&_.shiki]:font-mono [&_.shiki]:text-[0.8125rem] [&_.shiki]:leading-[1.375rem]"
        dangerouslySetInnerHTML={{ __html: highlightedCode }}
      />
    </CodeBlock>
  );
}
