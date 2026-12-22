/** Release information appears once in the Store 6 reading shell. */
export function Store6Banner() {
  return (
    <div
      aria-label="Store 6 release status"
      className="bg-surface-secondary text-foreground-secondary px-4 py-2 text-center text-xs leading-[1.125rem] sm:px-6"
      role="note"
    >
      Store 6 is in alpha. 6.0.0-alpha01 is on Maven Central, and its APIs can change.
    </div>
  );
}
