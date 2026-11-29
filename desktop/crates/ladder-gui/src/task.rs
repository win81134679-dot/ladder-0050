//! 背景工作（照淨機 Sweep 的 task.rs）：一條執行緒、一條 mpsc，進度與結果都經由它回到畫面。

use std::sync::mpsc::{self, Receiver, Sender};

use eframe::egui;

enum Msg<P, R> {
    Progress(P),
    Done(R),
}

pub struct Task<P, R> {
    rx: Receiver<Msg<P, R>>,
    pub progress: P,
}

/// 背景執行緒拿到的回報管道。
pub struct Reporter<P, R> {
    tx: Sender<Msg<P, R>>,
    ctx: egui::Context,
}

impl<P, R> Reporter<P, R> {
    pub fn progress(&self, p: P) {
        let _ = self.tx.send(Msg::Progress(p));
        self.ctx.request_repaint();
    }
}

pub fn spawn<P, R>(ctx: &egui::Context, work: impl FnOnce(&Reporter<P, R>) -> R + Send + 'static) -> Task<P, R>
where
    P: Default + Send + 'static,
    R: Send + 'static,
{
    let (tx, rx) = mpsc::channel();
    let reporter = Reporter { tx, ctx: ctx.clone() };
    std::thread::spawn(move || {
        let result = work(&reporter);
        let _ = reporter.tx.send(Msg::Done(result));
        reporter.ctx.request_repaint();
    });
    Task { rx, progress: P::default() }
}

impl<P, R> Task<P, R> {
    /// 收進度；做完了回傳結果。執行緒沒送結果就結束（panic）時回 `Crashed`，畫面才不會永遠停在「更新中」。
    pub fn poll(&mut self) -> Poll<R> {
        loop {
            match self.rx.try_recv() {
                Ok(Msg::Progress(p)) => self.progress = p,
                Ok(Msg::Done(r)) => return Poll::Done(r),
                Err(mpsc::TryRecvError::Empty) => return Poll::Running,
                Err(mpsc::TryRecvError::Disconnected) => return Poll::Crashed,
            }
        }
    }
}

pub enum Poll<R> {
    Running,
    Done(R),
    Crashed,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn wait<P, R>(t: &mut Task<P, R>) -> Option<R> {
        for _ in 0..500 {
            match t.poll() {
                Poll::Done(r) => return Some(r),
                Poll::Crashed => return None,
                Poll::Running => std::thread::sleep(std::time::Duration::from_millis(10)),
            }
        }
        panic!("背景工作 5 秒內沒做完");
    }

    #[test]
    fn progress_then_result_arrive_in_order() {
        let ctx = egui::Context::default();
        let mut t = spawn(&ctx, |r: &Reporter<u32, &'static str>| {
            r.progress(1);
            r.progress(2);
            "好了"
        });
        assert_eq!(wait(&mut t), Some("好了"));
        assert_eq!(t.progress, 2, "結果之前送的進度都收到");
    }

    #[test]
    fn a_panicking_worker_is_reported_not_hung() {
        let ctx = egui::Context::default();
        let mut t = spawn(&ctx, |_: &Reporter<(), ()>| panic!("故意的"));
        assert!(wait(&mut t).is_none());
    }
}
