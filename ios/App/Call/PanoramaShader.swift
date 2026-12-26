/// The same sums as the web page's shader (see "Look-around renderer" in viewer/index.html).
enum PanoramaShader {
    static let valueCount = 14

    // u[0] yaw (positive looks right), u[1] pitch (positive looks up), u[2] tangent of half the view's
    // height, u[3] width over height, u[4] and u[5] how the 360 picture is stored (see FrameTextures).
    // u[6] is 1 while there is a sharp picture: an ordinary flat view taken in the direction u[7] u[8],
    // which reaches u[9] sideways and u[10] up; u[11] is the strip along its top that carries the
    // marker, u[12] and u[13] how it is stored.
    static let source = """
    #include <metal_stdlib>
    using namespace metal;

    struct Corner {
        float4 position [[position]];
        float2 ndc;
    };

    vertex Corner corner(uint n [[vertex_id]]) {
        float2 at = float2((n & 1) ? 1.0 : -1.0, (n & 2) ? 1.0 : -1.0);
        Corner made;
        made.position = float4(at, 0.0, 1.0);
        made.ndc = at;
        return made;
    }

    static float3 colour(float y, float2 c, bool full) {
        c -= 0.501961;
        if (full) { return float3(y + 1.402 * c.y, y - 0.344136 * c.x - 0.714136 * c.y, y + 1.772 * c.x); }
        y = (y - 0.062745) * 1.164384;
        return float3(y + 1.596027 * c.y, y - 0.391762 * c.x - 0.812968 * c.y, y + 2.017232 * c.x);
    }

    fragment float4 look(Corner in [[stage_in]], constant float *u [[buffer(0)]],
                         texture2d<float> aroundY [[texture(0)]], texture2d<float> aroundU [[texture(1)]], texture2d<float> aroundV [[texture(2)]],
                         texture2d<float> sharpY [[texture(3)]], texture2d<float> sharpU [[texture(4)]], texture2d<float> sharpV [[texture(5)]],
                         sampler wrapped [[sampler(0)]], sampler clamped [[sampler(1)]]) {
        const float pi = 3.141592653589793;
        float3 d = normalize(float3(in.ndc.x * u[3] * u[2], in.ndc.y * u[2], -1.0));
        float cp = cos(u[1]), sp = sin(u[1]);
        d = float3(d.x, d.y * cp - d.z * sp, d.y * sp + d.z * cp);
        float cy = cos(u[0]), sy = sin(u[0]);
        d = float3(d.x * cy - d.z * sy, d.y, d.x * sy + d.z * cy);
        float2 at = float2(atan2(d.x, -d.z) / (2.0 * pi) + 0.5, 0.5 - asin(clamp(d.y, -1.0, 1.0)) / pi);
        float2 c = u[4] > 0.5 ? float2(aroundU.sample(wrapped, at).r, aroundV.sample(wrapped, at).r) : aroundU.sample(wrapped, at).rg;
        float3 seen = colour(aroundY.sample(wrapped, at).r, c, u[5] > 0.5);
        if (u[6] > 0.5) {
            // Turn this point's direction back into the sharp picture's own frame, then see where it lands.
            float scy = cos(u[7]), ssy = sin(u[7]);
            float3 e = float3(d.x * scy + d.z * ssy, d.y, -d.x * ssy + d.z * scy);
            float scp = cos(u[8]), ssp = sin(u[8]);
            e = float3(e.x, e.y * scp + e.z * ssp, -e.y * ssp + e.z * scp);
            if (e.z < -0.001) {
                float2 q = float2(e.x, e.y) / (-e.z) / float2(u[9], u[10]);
                float edge = max(abs(q.x), abs(q.y));
                if (edge < 1.0) {
                    float2 spot = float2(q.x * 0.5 + 0.5, u[11] + (1.0 - u[11]) * (0.5 - q.y * 0.5));
                    float2 sc = u[12] > 0.5 ? float2(sharpU.sample(clamped, spot).r, sharpV.sample(clamped, spot).r) : sharpU.sample(clamped, spot).rg;
                    float3 near = colour(sharpY.sample(clamped, spot).r, sc, u[13] > 0.5);
                    // Fades into the small picture near its edges, so the join does not show as a line.
                    seen = mix(seen, near, 1.0 - smoothstep(0.88, 1.0, edge));
                }
            }
        }
        return float4(saturate(seen), 1.0);
    }
    """
}
