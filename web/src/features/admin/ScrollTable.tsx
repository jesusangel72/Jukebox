import type { ReactNode } from "react";

/** Tabla que se desplaza en horizontal dentro de su caja (móviles estrechos) sin ensanchar la página; se alcanza con el teclado. */
export function ScrollTable({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="scroll-x" tabIndex={0} role="region" aria-label={label}>
      <table>{children}</table>
    </div>
  );
}
