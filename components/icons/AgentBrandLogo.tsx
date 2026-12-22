type AgentBrand = "cursor" | "claude" | "openai" | "vscode";

/** Official artwork; sources and ownership are recorded in public/brands/README.md. */
export function AgentBrandLogo({
  brand,
  size = 20,
  onDark = false,
  followsTheme = false,
}: {
  brand: AgentBrand;
  size?: number;
  /** For a badge with a fixed dark background. */
  onDark?: boolean;
  /** For a mark on a theme surface, where dark ink would disappear in the dark theme. */
  followsTheme?: boolean;
}) {
  if (brand === "cursor") {
    if (followsTheme) {
      return (
        <>
          <LogoImage className="dark:hidden" file="cursor" size={size} />
          <LogoImage className="hidden dark:block" file="cursor-light" size={size} />
        </>
      );
    }
    return <LogoImage file={onDark ? "cursor-light" : "cursor"} size={size} />;
  }

  const filter =
    onDark && brand === "claude" ? "brightness-0 invert"
    : onDark && brand === "openai" ? "invert"
    : followsTheme && brand === "openai" ? "dark:invert"
    : "";
  return <LogoImage className={filter} file={brand} size={size} />;
}

function LogoImage({ className = "", file, size }: { className?: string; file: AgentBrand | "cursor-light"; size: number }) {
  return (
    <img
      alt=""
      aria-hidden="true"
      className={`shrink-0 object-contain ${className}`}
      height={size}
      src={`/brands/${file}.svg`}
      style={{ width: size, height: size }}
      width={size}
    />
  );
}
