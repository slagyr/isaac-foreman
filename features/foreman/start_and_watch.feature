Feature: Foreman — start or signal, then keep watching
  Sending work to a machine and then following it is one job, so it is
  one command. `isaac foreman start <machine> <id> --event <event>`
  births the instance and fires the event in the same call, the way
  POST /foreman/instances does with an event. `--watch` on start or
  signal keeps the command open afterwards and follows that instance
  exactly as `foreman watch <machine> <id>` would; `--until <states>`
  does the same and exits 0 once the instance is in a listed state.
  The watch is listening before the event fires, so no transition is
  missed, and each transition is printed once.

  Background:
    Given an Isaac root at "target/test-state"
    And default Grover setup
    And the isaac file "config/machines/lighthouse-watch.edn" exists with:
      """
      {:initial :dark
       :transitions [{:start :dark :event :dusk :end :lit}
                     {:start :lit  :event :dawn :end :dark}]}
      """

  @wip
  Scenario: start with an event and --watch births, fires, and keeps following
    When isaac is run in the background with "foreman start lighthouse-watch beacon-7 --event dusk --watch"
    Then the stdout eventually contains "beacon-7: dark -> lit (dusk)"
    When isaac is run with "foreman signal lighthouse-watch beacon-7 dawn"
    Then the stdout eventually contains "beacon-7: lit -> dark (dawn)"

  @wip
  Scenario: start with an event and --until exits once the state is reached
    When isaac is run with "foreman start lighthouse-watch beacon-7 --event dusk --until lit"
    Then the stdout contains "beacon-7: dark"
    And the stdout contains "beacon-7: dark -> lit (dusk)"
    And the exit code is 0

  @wip
  Scenario: signal with --watch fires and keeps following
    When isaac is run with "foreman start lighthouse-watch beacon-7"
    And isaac is run in the background with "foreman signal lighthouse-watch beacon-7 dusk --watch"
    Then the stdout eventually contains "beacon-7: dark -> lit (dusk)"
    When isaac is run with "foreman signal lighthouse-watch beacon-7 dawn"
    Then the stdout eventually contains "beacon-7: lit -> dark (dawn)"

  @wip
  Scenario: an event the machine rejects fails at once instead of watching
    When isaac is run with "foreman start lighthouse-watch beacon-7 --event earthquake --watch"
    Then the stderr contains "no transition for earthquake from dark"
    And the exit code is 1
