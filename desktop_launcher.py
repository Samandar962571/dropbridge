"""Desktop entry point; never show a GUI error dialog for CI self-tests."""
import sys


def launch():
    if len(sys.argv)==3 and sys.argv[1]=="--apply-update":
        from desktop.update_helper import apply
        raise SystemExit(apply(sys.argv[2]))
    # Import inside the guarded path: frozen import failures must also be
    # captured instead of opening a PyInstaller exception dialog on CI.
    if len(sys.argv) == 3 and sys.argv[1] == "--self-test":
        from desktop.selftest_runner import run_self_test

        def checks(report, stage):
            stage("Import desktop application")
            from desktop.main import self_test
            self_test(report, stage)

        raise SystemExit(run_self_test(sys.argv[2], checks))

    from desktop.main import main
    main()


if __name__ == "__main__":
    launch()
