import { paymentScope, readSession, signPayment } from "@/lib/server/session";

/** No upstream call. The browser must record the proof before it can initiate the transfer. */
export async function PUT(request: Request) {
  const session = await readSession();
  if (!session) return new Response(null, { status: 401 });

  const key = request.headers.get("Idempotency-Key");
  if (!key || !/^[A-Za-z0-9-]{8,64}$/.test(key)) return new Response(null, { status: 400 });
  const body = await request.text();
  return Response.json({ scope: paymentScope(session), proof: signPayment(session, key, body) }, {
    headers: { "Cache-Control": "no-store" },
  });
}
