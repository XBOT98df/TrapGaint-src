import { cn } from "@/lib/utils";
import ShinyText from "./ShinyText";

interface VersionCardProps {
  version: string;
  displayName: string;
  loaderLabel?: string;
  installed: boolean;
  selected: boolean;
  hideVersionLabel?: boolean;
  subtitle?: string;
  contentAlignment?: "center" | "upper";
  subtitlePlacement?: "inline" | "border-float";
  loaderLabelPlacement?: "none" | "border-float-top";
  isMiscLoader?: boolean;
  onClick: () => void;
}

export function VersionCard({
  version,
  displayName,
  loaderLabel,
  installed,
  selected,
  hideVersionLabel = false,
  subtitle,
  contentAlignment = "center",
  subtitlePlacement = "inline",
  loaderLabelPlacement = "none",
  isMiscLoader = false,
  onClick,
}: VersionCardProps) {
  // Extract the Minecraft version number (e.g., "1.21.11" from "1.21.11-forge-53.0.3")
  const mcVersion = displayName;
  const fullVersionName = version;
  const isUpperAligned = contentAlignment === "upper";
  const isFloatingSubtitle = subtitlePlacement === "border-float";
  const isFloatingLoaderLabel = loaderLabelPlacement === "border-float-top" && Boolean(loaderLabel);
  
  // Use Panchang font for misc loader, Bebas Neue for others
  const fontFamily = isMiscLoader ? "'Panchang', sans-serif" : "'Bebas Neue', sans-serif";

  return (
    <button
      onClick={onClick}
      className={cn(
        "relative w-full flex flex-col items-center min-h-[140px] transition-all duration-200 group",
        "bg-transparent border border-white/[0.08] -mt-px -ml-px",
        isUpperAligned ? "justify-start pt-10 pb-4" : "justify-center py-6",
        isFloatingSubtitle || isFloatingLoaderLabel ? "overflow-visible" : "overflow-hidden",
        "hover:bg-white/[0.03]",
        selected && "bg-white/[0.06]"
      )}
    >
      <div className="text-center relative z-10 w-full px-2">
        {installed ? (
          <>
            <ShinyText
              text={mcVersion}
              speed={2}
              delay={2}
              yoyo={false}
              className="font-bold block text-4xl"
              style={{ fontFamily }}
              color="#ffffff"
              shineColor="#10b981"
              spread={120}
              direction="left"
            />
            {!hideVersionLabel && (
              <div className="text-xs text-white/50 mt-1 font-mono break-words" style={{ fontFamily }}>
                {fullVersionName}
              </div>
            )}
            {subtitle && !isFloatingSubtitle && (
              <div
                className="mt-2 text-sm text-white/78 break-words leading-tight"
                style={{ fontFamily, letterSpacing: "0.04em" }}
              >
                {subtitle}
              </div>
            )}
          </>
        ) : (
          <>
            <span className="font-bold text-white/30 block text-4xl transition-colors group-hover:text-white/40" style={{ fontFamily }}>
              {mcVersion}
            </span>
            {!hideVersionLabel && (
              <div className="text-xs text-white/20 mt-1 font-mono break-words" style={{ fontFamily }}>
                {fullVersionName}
              </div>
            )}
            {subtitle && !isFloatingSubtitle && (
              <div
                className="mt-2 text-sm text-white/40 break-words leading-tight"
                style={{ fontFamily, letterSpacing: "0.04em" }}
              >
                {subtitle}
              </div>
            )}
          </>
        )}
      </div>

      {loaderLabel && isFloatingLoaderLabel && (
        <div
          className="pointer-events-none absolute left-1/2 top-0 z-20 -translate-x-1/2 -translate-y-1/2 bg-black px-4 py-1 text-[13px] uppercase tracking-[0.18em] text-white/50 max-w-[80%] truncate transition-colors group-hover:text-white/70"
          style={{ fontFamily }}
        >
          {loaderLabel}
        </div>
      )}
      
      {subtitle && isFloatingSubtitle && (
        <div
          className="pointer-events-none absolute left-1/2 bottom-0 z-20 -translate-x-1/2 translate-y-1/2 bg-black px-4 py-1 text-sm text-white/88 max-w-[85%] truncate transition-colors group-hover:text-white"
          style={{ fontFamily, letterSpacing: "0.04em" }}
        >
          {subtitle}
        </div>
      )}
    </button>
  );
}
