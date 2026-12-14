'use client'

import { useSession } from "next-auth/react";
import Link from "next/link";
import Dashboard from '@/components/Dashboard';

export default function HomeClient() {
    const { data: session, status } = useSession();

    if (status === "loading") {
        return (
            <main className="flex min-h-screen flex-col items-center justify-center p-6">
                <div className="text-center">
                    <p className="text-slate-400">Loading...</p>
                </div>
            </main>
        );
    }

    if (!session) {
        return (
            <main className="flex min-h-screen flex-col items-center justify-center p-6">
                <div className="text-center space-y-6">
                    <h1 className="wordmark">
                        Nutrition App
                    </h1>
                    <p className="text-slate-400">Please sign in to view your dashboard.</p>
                    <Link href="/api/auth/signin" className="btn btn-primary">
                        Get Started
                    </Link>
                </div>
            </main>
        );
    }

    return <Dashboard />;
}
