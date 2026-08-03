import React, { useEffect, useState } from 'react'
import { motion } from 'framer-motion'
import { Plus } from 'lucide-react'

// Interface for grid configuration structure
interface GridConfig {
  numCards: number // Total number of cards to display
  cols: number // Number of columns in the grid
}

const AnimatedLoadingSkeleton = () => {
  const [windowWidth, setWindowWidth] = useState(0) // State to store window width for responsiveness

  // Dynamically calculates grid configuration based on window width
  const getGridConfig = (width: number): GridConfig => {
    const numCards = 12 // Increased number of cards for full screen
    const cols = width >= 1280 ? 4 : width >= 1024 ? 3 : 2 // Set columns based on screen width
    return {
      numCards,
      cols
    }
  }

  // Handles window resize events and updates the window width
  useEffect(() => {
    setWindowWidth(window.innerWidth)
    const handleResize = () => setWindowWidth(window.innerWidth)
    window.addEventListener('resize', handleResize)
    return () => window.removeEventListener('resize', handleResize)
  }, [])

  // Variants for frame animations
  const frameVariants = {
    hidden: { opacity: 0 }, // Initial state (hidden)
    visible: { opacity: 1, transition: { duration: 0.5 } } // Transition to visible state
  }

  // Variants for individual card animations
  const cardVariants = {
    hidden: { opacity: 0 }, // Initial state
    visible: (i: number) => ({ // Animate based on card index
      opacity: 1,
      transition: { delay: i * 0.06, duration: 0.3 } // Staggered animation
    })
  }

  const config = getGridConfig(windowWidth) // Get current grid configuration

  return (
    <motion.div
      className="w-full h-full"
      variants={frameVariants}
      initial="hidden"
      animate="visible"
    >
      <div className="relative overflow-hidden bg-transparent h-full">
        <div className="-translate-x-1/2 -top-px pointer-events-none absolute left-1/2 w-screen border-t border-white/10" />
        {/* Grid of animated cards */}
        <div className="grid grid-cols-2 lg:grid-cols-3 xl:grid-cols-4 w-full border-l border-white/10">
          {[...Array(config.numCards)].map((_, i) => (
            <motion.div
              key={i}
              variants={cardVariants}
              initial="hidden"
              animate="visible"
              custom={i}
              className="relative h-[100px] overflow-hidden flex border-b border-r border-white/10 bg-transparent"
            >
              <Plus className="-right-[12.5px] -bottom-[12.5px] absolute z-20 size-6 text-white/20 hidden md:block pointer-events-none" strokeWidth={1} />
              <div className="absolute inset-0 bg-[linear-gradient(to_right,#80808012_1px,transparent_1px),linear-gradient(to_bottom,#80808012_1px,transparent_1px)] bg-[size:32px_32px] [mask-image:radial-gradient(ellipse_50%_50%_at_50%_50%,#000_70%,transparent_100%)] z-10 pointer-events-none"></div>
              {/* Card content placeholders */}
              <div className="flex w-full items-center gap-3 px-6 py-4">
                <div className="flex min-w-0 flex-1 flex-col gap-2">
                  <motion.div
                    className="h-5 w-3/5 rounded bg-white/[0.06]"
                    animate={{
                      opacity: [0.4, 0.8, 0.4],
                    }}
                    transition={{ duration: 1.8, repeat: Infinity, delay: i * 0.08 }}
                  />
                  <motion.div
                    className="h-3.5 w-2/5 rounded bg-white/[0.04]"
                    animate={{
                      opacity: [0.3, 0.6, 0.3],
                    }}
                    transition={{ duration: 1.8, repeat: Infinity, delay: i * 0.08 + 0.2 }}
                  />
                </div>
                <motion.div
                  className="h-7 w-12 rounded-full bg-white/[0.05] shrink-0"
                  animate={{
                    opacity: [0.3, 0.6, 0.3],
                  }}
                  transition={{ duration: 1.8, repeat: Infinity, delay: i * 0.08 + 0.1 }}
                />
              </div>
            </motion.div>
          ))}
        </div>
        <div className="-translate-x-1/2 -bottom-px pointer-events-none absolute left-1/2 w-screen border-b border-white/10" />
      </div>
    </motion.div>
  )
}

export default AnimatedLoadingSkeleton
