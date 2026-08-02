import * as React from 'react'
import { cn } from '@/lib/utils'

export interface AnimatedInputProps
  extends React.InputHTMLAttributes<HTMLInputElement> {}

function AnimatedInput({ 
  ref, 
  className, 
  type, 
  ...props 
}: AnimatedInputProps & { ref?: React.RefObject<HTMLInputElement | null> }) {
  return (
    <div className="group/input relative w-full transition duration-300">
      <input
        type={type}
        className={cn(
          `relative z-10 flex w-full bg-zinc-900 px-4 py-3 text-base text-white transition duration-300 
          placeholder:text-zinc-500 
          border border-transparent hover:border-[#3DF56B]/50 focus:border-[#3DF56B]
          focus-visible:outline-none 
          disabled:cursor-not-allowed disabled:opacity-50`,
          className,
        )}
        ref={ref}
        {...props}
      />
    </div>
  )
}

AnimatedInput.displayName = 'AnimatedInput'

export { AnimatedInput }
