type Point = { x: number; y: number };

/** Two fingers, and only two, in opposite corners of the screen: small hands seldom manage that. */
export function opens(fingers: readonly Point[], { width, height }: { width: number; height: number }) {
  if (fingers.length !== 2 || !width || !height) return false;
  const corner = Math.min(width, height) * 0.35;
  const side = ({ x, y }: Point) => [x < corner ? -1 : x > width - corner ? 1 : 0, y < corner ? -1 : y > height - corner ? 1 : 0];
  const [[ax, ay], [bx, by]] = fingers.map(side);
  return !!ax && !!ay && ax === -bx && ay === -by;
}
