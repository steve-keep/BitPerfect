import type { NextConfig } from "next";

const nextConfig: NextConfig = {
  output: "export",
  basePath: "/CDPocket",
  images: {
    unoptimized: true,
  },
};

export default nextConfig;
