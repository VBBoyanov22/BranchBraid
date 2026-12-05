export function LoadingStatus({ children, className }: { children: string; className?: string }) {
  return (
    <p className={className ? `loading-status ${className}` : "loading-status"} role="status">
      <span className="loading-indicator" aria-hidden="true" />
      {children}
    </p>
  );
}
