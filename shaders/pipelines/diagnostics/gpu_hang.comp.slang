// Deliberately hangs the GPU: used only by the Aftermath crash-dump self-test
// (diagnostics.test-gpu-crash = true). The interlocked write keeps the loop from being
// optimized away; one thread spins until Windows TDR / the driver reports device lost.

[[vk::binding(0, 0)]] public RWStructuredBuffer<uint> hangSink;

[shader("compute")]
[numthreads(1, 1, 1)]
public void main() {
    uint previous;
    for (;;) {
        InterlockedAdd(hangSink[0], 1u, previous);
    }
}
