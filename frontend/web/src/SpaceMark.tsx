// Keep a space's mark stable when the list is filtered or sorted.
export function SpaceMark({ seed }: { seed: number }) {
  const type = seed % 6;
  return (
    <svg
      viewBox="0 0 72 72"
      aria-hidden="true"
      className="space-mark"
      fill="currentColor"
    >
      {type === 0 && (
        <>
          {Array.from({ length: 9 }, (_, i) => (
            <path
              key={i}
              d="M0 0h40v40H0z"
              fill="none"
              stroke="currentColor"
              strokeWidth={2}
              transform={`translate(${i * 3.5 + 2} ${30 - i * 3.5})`}
            />
          ))}
          <path d="M30 2h40v40H30Z" fill="var(--signal)" />
        </>
      )}
      {type === 1 && (
        <>
          {Array.from({ length: 8 }, (_, i) => (
            <rect
              key={i}
              x="32"
              y="1"
              width="8"
              height="70"
              transform={`rotate(${i * 22.5},36,36)`}
            />
          ))}
          <circle cx="36" cy="36" r="12" fill="var(--signal)" />
        </>
      )}
      {type === 2 && (
        <>
          <circle cx="37" cy="20" r="18" fill="var(--signal)" />
          {[0, 1, 2, 3, 4, 5, 6].map((i) => (
            <path
              key={i}
              d="M2 37q17-12 34 0t34 0"
              fill="none"
              stroke="currentColor"
              strokeWidth="3"
              transform={`translate(0 ${i * 4.2})`}
            />
          ))}
        </>
      )}
      {type === 3 && (
        <>
          <path
            d="M2 2h34v34H2a34 34 0 0 1 34-34ZM36 36a34 34 0 0 1 34-34v34ZM2 36a34 34 0 0 1 34 34H2Z"
            fillRule="evenodd"
          />
          <circle cx="53" cy="53" r="17" fill="var(--signal)" />
        </>
      )}
      {type === 4 && (
        <>
          {[0, 1, 2, 3].map((i) => (
            <path
              key={i}
              d="M0 70 22 2h11L11 70Z"
              transform={`translate(${13 * i} 0)`}
              fill={i === 1 ? "var(--signal)" : "currentColor"}
            />
          ))}
        </>
      )}
      {type === 5 && (
        <>
          <circle cx="36" cy="36" r="34" />
          {[28, 22, 16, 10].map((r) => (
            <circle
              key={r}
              cx="36"
              cy="36"
              r={r}
              fill="none"
              stroke="white"
              strokeWidth="2"
            />
          ))}
          <path d="M36 36V2a34 34 0 0 1 34 34Z" fill="var(--signal)" />
        </>
      )}
    </svg>
  );
}
