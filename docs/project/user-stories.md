# User Stories

What Settle does, told from the side of the people and systems that use it. Every acceptance test is checked by an automated test that runs in CI. **Pass** means that it is green, and links to it.

The stories were written after the features, to describe them. Work was planned with the [roadmap](../design/roadmap.md) and GitHub Issues.

## Sprints 1 and 2: Ledger and Payments API

### US01 – Make a Payment Between Two Customers

**User Story:** As an API client, I want to pay another customer of the same bank, so that the money moves at once and both balances are right.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | Both accounts are open and the payer has enough money | I submit a payment | It is `COMPLETED`, and one balanced ledger entry moves the money | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/payments/PaymentServiceTest.java 'PaymentServiceTest.onUsTransferCompletesAndPostsOneBalancedEntry') |
| 2 | The payer does not have enough money | I submit a payment | It is `REJECTED` and no money moves | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/payments/PaymentServiceTest.java 'PaymentServiceTest.insufficientFundsRejectsThePaymentWithNoLedgerEffect') |
| 3 | An account does not exist | I submit a payment | I get an error that names the problem | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/PaymentApiTest.java 'PaymentApiTest.unknownAccountIs422ProblemDetails') |
| 4 | I send an amount as a number instead of text | I submit a payment | The request is refused, so no amount is ever rounded | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/StrictInputTest.java 'StrictInputTest.anAmountThatIsNotAStringIsRefused') |

---

### US02 – Retry a Request Safely

**User Story:** As an API client, I want to repeat a request when I am not sure that it arrived, so that a retry never pays twice.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | I submitted a payment | I send the same request with the same key | I get the original response and money moves once | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/IdempotencyApiTest.java 'IdempotencyApiTest.retryWithSameKeyAndBodyReturnsTheOriginalResponseAndMovesMoneyOnce') |
| 2 | I used a key before | I send a different payment with it | It is refused and nothing is processed | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/IdempotencyApiTest.java 'IdempotencyApiTest.sameKeyWithDifferentBodyIsRejectedAndProcessesNothing') |
| 3 | I send the same request many times at the same moment | They are processed | One payment exists and every answer is the same | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/ConcurrentDuplicateRequestTest.java 'ConcurrentDuplicateRequestTest.simultaneousDuplicatesCreateOnePaymentAndAllGetTheSameResponse') |
| 4 | I leave out the key | I submit a payment | The request is refused | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/PaymentApiTest.java 'PaymentApiTest.missingIdempotencyKeyIs400') |

---

### US03 – Trust a Busy Account

**User Story:** As a customer, I want my balance to stay right when many payments use my account at once, so that I am never charged wrongly or overdrawn.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | Many payments use one account at once | They are processed | No update is lost | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/concurrency/HotAccountConcurrencyTest.java 'HotAccountConcurrencyTest.settleLosesNoUpdatesOnAHotAccount') |
| 2 | They add up to more than the balance | They are processed | The account never goes below its limit | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/concurrency/HotAccountConcurrencyTest.java 'HotAccountConcurrencyTest.settleNeverOverdrawsUnderContention') |
| 3 | Two accounts pay each other at the same time | The payments are processed | They do not block each other for good, and no money is lost | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/concurrency/OppositeDirectionConcurrencyTest.java 'OppositeDirectionConcurrencyTest.transfersBothWaysBetweenTwoAccountsDoNotDeadlockOrLoseMoney') |

---

### US04 – Keep an Unchangeable History

**User Story:** As an auditor, I want every movement of money to stay on record, so that any balance can be proven from its history.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | An entry is committed | Someone tries to change or delete it | The database refuses, even for the owner of the tables | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/ledger/AppendOnlyLedgerTest.java 'AppendOnlyLedgerTest.evenTheOwnerIsBlockedByTriggers') |
| 2 | An entry does not add up to zero | It is committed | The database refuses it | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/ledger/BalancedEntryConstraintTest.java 'BalancedEntryConstraintTest.unbalancedEntryIsRejectedAtCommit') |
| 3 | Many random entries were posted | I add up the postings of an account | The result equals the stored balance | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/ledger/CachedBalancePropertyTest.java 'CachedBalancePropertyTest.randomBalancedEntriesKeepCachedBalancesProvable') |

---

## Sprint 3: Payments to Other Banks

### US05 – Pay Someone at Another Bank

**User Story:** As an API client, I want to pay an account at another bank, so that customers can pay people who do not bank here.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | The account exists at the other bank | I submit a payment | The bank is credited and the payment is `CLEARED` | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/EndToEndTest.java 'EndToEndTest.paymentToAnExistingAccountClearsEndToEnd') |
| 2 | The account does not exist there | I submit a payment | The bank rejects it and the payer is refunded | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/EndToEndTest.java 'EndToEndTest.paymentToAnUnknownAccountIsReversedEndToEnd') |
| 3 | The bank sends the same report several times | The reports arrive | The payment changes once | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/payments/StatusReportTest.java 'StatusReportTest.redeliveredReportHasNoSecondEffect') |

---

## Sprints 4 and 5: Failure Handling and Reliable Messaging

### US06 – Never Guess After a Timeout

**User Story:** As a customer, I want my payment not to be refunded or repeated on a guess, so that money is not paid twice when a bank goes silent.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | The other bank does not answer | Time passes | The payment stays `UNKNOWN` and is not refunded | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/payments/UnknownOutcomeTest.java 'UnknownOutcomeTest.noAnswerNeverReversesHoweverLongItLasts') |
| 2 | The bank did pay, but its answer was lost | Settle asks what happened | The payment is cleared | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/payments/UnknownOutcomeTest.java 'UnknownOutcomeTest.enquiryThatFindsTheCreditClearsThePayment') |
| 3 | The bank never received the instruction | The instruction can no longer arrive | The payer is refunded | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/payments/UnknownOutcomeTest.java 'UnknownOutcomeTest.notReceivedReversesOnlyAfterTheInstructionCanNoLongerArrive') |
| 4 | The bank crashes after paying | It is back | The payment is found to have been paid once | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/FailureScenariosTest.java 'FailureScenariosTest.bankThatCrashesAfterCreditingIsFoundToHavePaidOnceItIsBack') |

---

### US07 – Lose Nothing in a Crash

**User Story:** As an operator, I want accepted payments to survive a crash of Settle, so that no customer has to submit them again.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | Settle crashes right after accepting a payment | It runs again | The instruction is sent | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/payments/CrashBetweenStepsTest.java 'CrashBetweenStepsTest.crashRightAfterTheCommitIsMadeUpForByTheRelay') |
| 2 | Settle crashes after the bank answered | The instruction is sent again | It has the same id, so the bank pays once | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/payments/CrashBetweenStepsTest.java 'CrashBetweenStepsTest.crashAfterTheBankAnsweredSendsAgainUnderTheSameMessageId') |
| 3 | A bank keeps failing | Settle gives up | The instruction is listed for an operator | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/payments/DeliveryRetryTest.java 'DeliveryRetryTest.aBankThatKeepsFailingEndsInADeadLetterBeforeExpiry') |

---

### US08 – Repair a Stuck Payment

**User Story:** As an operator, I want to decide a payment that Settle cannot resolve, so that it does not stay open forever.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | A payment has been unresolved for some time | I open the list | I see it | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/OperationsApiTest.java 'OperationsApiTest.listsAnUnresolvedPaymentOnceItIsOldEnough') |
| 2 | The instruction can still arrive | I try to refund the payment | The refund is refused | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/payments/DeliveryRetryTest.java 'DeliveryRetryTest.anOperatorCannotRefundWhileTheInstructionCanStillArrive') |
| 3 | I leave out my name or a reason | I try to repair a payment | The repair is refused | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/OperationsApiTest.java 'OperationsApiTest.repairNeedsANameAndAReasonAndASafeMoment') |
| 4 | I repaired a payment | Someone tries to change the record of it | The database refuses | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/payments/DeliveryRetryTest.java 'DeliveryRetryTest.operatorActionsCannotBeRewritten') |

---

### US09 – See and Break Things in the Console

**User Story:** As an operator, I want a page that shows a payment's whole story and lets me make the bank fail, so that I can see how each failure ends.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | A payment was made | I open its history | Every step is shown in order | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/ConsoleApiTest.java 'ConsoleApiTest.historyTellsTheWholeStoryInOrder') |
| 2 | The bank contradicted itself | I open the desk | The conflict stays open until someone reviews it | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/ConsoleApiTest.java 'ConsoleApiTest.anUnreviewedConflictIsOpenUntilSomeoneReviewsIt') |
| 3 | I choose a failure in the lab | I make a payment | Only that payment meets the failure, and both sides' books are compared | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/FailureLabTest.java 'FailureLabTest.everyFailureEndsAsItSaysWithTheTimingsOfTheOnlineInstallation') |

---

## Sprints 6 and 7: Proof, Settlement and Reconciliation

### US10 – Check the Books on Demand

**User Story:** As an auditor, I want to check every accounting rule on a running system, so that I do not have to take its word for it.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | The database is healthy | I run the check | It passes | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/invariants/InvariantCheckCommandTest.java 'InvariantCheckCommandTest.aHealthyDatabasePasses') |
| 2 | A stored balance is wrong | I run the check | It is reported | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/invariants/InvariantCheckerTest.java 'InvariantCheckerTest.detectsStaleCachedBalance') |
| 3 | Both programs are killed at random while clients pay | The faults stop | Nothing was lost or paid twice | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/chaos/ChaosTest.java 'ChaosTest.nothingIsLostOrPaidTwice') |

---

### US11 – Settle with Other Banks Daily

**User Story:** As a bank, I want to receive one total for all payments of a day, so that we settle once instead of for every payment.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | Payments cleared before the cut-off | The cycle settles | One entry pays every bank its total | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/settlement/SettlementTest.java 'SettlementTest.oneEntryPaysEveryBankItsNetPosition') |
| 2 | A payment clears exactly at the cut-off | The cycle settles | It belongs to the next cycle | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/settlement/SettlementTest.java 'SettlementTest.theCutOffDecidesTheCycleToTheInstant') |
| 3 | A cycle is already settled | Settlement runs again | Nothing is posted | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/settlement/SettlementTest.java 'SettlementTest.settlingAgainPostsNothing') |

---

### US12 – Compare the Bank's Statement

**User Story:** As an operator, I want every line of a bank's statement compared with our records, so that differences are found and explained.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | The statement agrees | It is compared | Every payment matches and nothing is raised | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/reconciliation/ReconciliationTest.java 'ReconciliationTest.aStatementThatAgreesMatchesEveryPaymentAndRaisesNothing') |
| 2 | The statement has a missing, extra or altered line | It is compared | Each difference is raised with its reason | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/reconciliation/ReconciliationTest.java 'ReconciliationTest.everyMismatchIsRaisedWithItsReason') |
| 3 | A difference is open | I close it with a name and a reason | It is closed once and the decision is kept | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/reconciliation/ReconciliationTest.java 'ReconciliationTest.anExceptionIsResolvedOnceByAPersonWithAReason') |

---

## Sprints 8 and 9: Observability and Hardening

### US13 – Follow One Payment Through the Logs

**User Story:** As an operator, I want one id that finds everything about a payment, so that I can explain what happened to it.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | A payment goes to another bank and back | I search for its id | Its log lines and its trace belong together, here and at the bank | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/observability/TraceabilityTest.java 'TraceabilityTest.oneTraceAndOneCorrelationIdFollowThePaymentToTheBankAndBack') |
| 2 | Settle crashed during the payment | Another process finishes it | It stays in the same trace | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/observability/TraceabilityTest.java 'TraceabilityTest.workTakenOverAfterACrashStaysInTheTraceOfTheSubmission') |

---

### US14 – Keep Working When One Part Hangs

**User Story:** As a customer, I want my payment to go through when another bank or account is stuck, so that one problem does not stop everybody.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | Every call to a bank hangs | The cut-off passes | The cycle still settles | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/StalledBankTest.java 'StalledBankTest.cyclesSettleWhileEveryCallToTheBankIsStuck') |
| 2 | One customer's account is locked | Others pay | Only that customer's payments wait | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/LockContentionTest.java 'LockContentionTest.aLockedCustomerAccountHoldsUpOnlyItsOwnPayments') |
| 3 | A request is too large | It arrives | It is refused without being read | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/api/RequestLimitsTest.java 'RequestLimitsTest.aBodyThatSaysItIsTooLargeIsRefusedUnread') |

---

### US15 – Keep Strangers Out

**User Story:** As an operator, I want a login when Settle runs online, so that only I can see payments and repair them.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | I am not signed in | I open the console | I am sent to the sign-in page | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/security/OperatorLoginTest.java 'OperatorLoginTest.aBrowserIsSentToSignInAndTheConsoleGetsA401') |
| 2 | A caller does not have the bank's token | It sends a report | The report is refused | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/security/OperatorLoginTest.java 'OperatorLoginTest.statusReportsNeedTheParticipantToken') |

---

### US16 – Keep Working When One Settle Dies

**User Story:** As a client, I want my payments to be taken even while one of Settle's processes fails, so that I can rely on it.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | Two Settles run | I send one request to both at once | One payment is made, and both give me the same answer | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/instances/TwoInstancesTest.java 'TwoInstancesTest.oneRequestSentToBothAtOnceMakesOnePayment') |
| 2 | Two Settles run | One is killed while payments are made | Every payment is taken and settled once | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/instances/TwoInstancesTest.java 'TwoInstancesTest.oneDiesInTheMiddleAndNothingIsLost') |
| 3 | I signed in at one | My next request reaches the other | I am still signed in | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/instances/SharedSessionTest.java 'SharedSessionTest.aLoginAndALogoutCountAtEveryInstance') |

---

### US17 – Look Around as a Guest

**User Story:** As a visitor, I want to see how Settle works without an account, so that nobody has to give me a password.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | Guests are let in | I choose to look around | I see the desk and settlement, without names | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/browser/ConsoleBrowserTest.java 'ConsoleBrowserTest.aGuestLooksAroundWithoutNamesAndPaysOnlyFromTheirOwnAccounts') |
| 2 | I am a guest | I send a request that guests are not offered | It is refused | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/security/GuestAccessTest.java 'GuestAccessTest.aGuestUsesWhatTheConsoleOffersAndNothingElse') |
| 3 | Nobody allowed guests | I ask to be one | There is no such page | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/security/GuestsNotLetInTest.java 'GuestsNotLetInTest.notUnlessBothAreTurnedOn') |

## Sprint 13: Several Banks and Incoming Payments

### US18 – Receive Money from Another Bank

**User Story:** As a customer, I want people at other banks to be able to pay me, so that my money arrives once and at once.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | I have an account | Another bank sends me a payment | I have the money at once, and the bank owes it | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/incoming/ReceiveInstructionTest.java 'ReceiveInstructionTest.anInstructionCreditsTheCustomerAndTheBankOwesTheAmount') |
| 2 | The bank sends copies of the message | They arrive together | I am credited once | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/incoming/ReceiveInstructionTest.java 'ReceiveInstructionTest.copiesThatArriveTogetherCreditOnce') |
| 3 | The account does not exist, or the payment is late | The bank sends it | It is turned away with a reason, and no money moves | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/incoming/ReceiveInstructionTest.java 'ReceiveInstructionTest.whatCannotBeCreditedIsRejectedWithItsReason') |

---

### US19 – Send Again Without Paying Twice

**User Story:** As a bank, I want to repeat a payment that got no answer, so that my customer's money is neither lost nor sent twice.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | Settle has decided my payment | I send the same message again | I get the same answer | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/incoming/ReceiveInstructionTest.java 'ReceiveInstructionTest.theSameMessageAgainGetsTheSameAnswerAndNoMoreMoney') |
| 2 | My payment expired without an answer | I ask, and Settle never had it | My customer keeps the money | [Pass](https://github.com/DiMpho-20/settle/blob/main/participant-simulator/src/test/java/dev/settle/simulator/PaymentSenderTest.java 'PaymentSenderTest.neverReceivedAfterTheExpiryLeavesTheMoneyWithTheCustomer') |
| 3 | We both sent payments today | The day is settled | Only the difference is paid | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/settlement/SettlementTest.java 'SettlementTest.bothDirectionsAreNettedPerBank') |

---

### US20 – Not Suffer from Another Bank's Trouble

**User Story:** As a bank, I want my payments to go on while another bank is down, so that I do not depend on it.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | One bank rejects everything and one is down | Payments go to all of us | Each takes the course of its own bank | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/SeveralBanksTest.java 'SeveralBanksTest.eachPaymentTakesTheCourseOfItsOwnBank') |
| 2 | Another bank knows its own secret | It reports in my name | It is refused | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/SeveralBanksTest.java 'SeveralBanksTest.aBankCannotReportForAnother') |

---

## Customer Accounts

### US21 – Have an Account of My Own

**User Story:** As somebody new, I want to sign up and get pretend money, so that I can send a payment myself.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | I have no account | I sign up and log in | I have R1,000 and can pay a friend | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/browser/CustomerBrowserTest.java 'CustomerBrowserTest.somebodyNewSignsUpAndPaysAFriend') |
| 2 | I press the button twice | Both arrive | I have one account and R1,000 once | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/customers/CustomerAccountsTest.java 'CustomerAccountsTest.theFormSentTwentyTimesAtOnceMakesOneCustomerAndOneCredit') |
| 3 | I am a customer | I try what belongs to the operator | It is refused | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/customers/CustomerAccountsTest.java 'CustomerAccountsTest.aCustomerHasTheirOwnAccountAndWhatEveryGuestHasAndNothingElse') |
| 4 | My connection drops while I pay | I press Send again | It is paid once | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/browser/CustomerBrowserTest.java 'CustomerBrowserTest.aPaymentWithoutAnAnswerIsMadeOnceWhenItIsSentAgain') |
| 5 | I want to leave | I delete my account | My name, email and password are gone, and the ledger still balances | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/customers/CustomerAccountsTest.java 'CustomerAccountsTest.whoDeletesTheirAccountIsForgottenAndTheLedgerStillBalances') |
| 6 | I have made payments | I open one, or my statement | I see what happened to it, and the balance after each movement | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/browser/CustomerBrowserTest.java 'CustomerBrowserTest.everythingAboutAPaymentCanBeFoundAgain') |
| 7 | Another customer has made a payment | I ask for it by its id, or send their key | I get neither their payment nor their answer | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/customers/CustomerAccountsTest.java 'CustomerAccountsTest.oneCustomerPaysAnotherAndNeitherSeesMoreThanTheirOwn') |

---

## Sprint 15: The Whole System at Once

### US22 – See at a Glance Whether All Is Well

**User Story:** As an operator, I want one page that says what happened today and what waits for me, so that I know where to look first.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | Payments were made, and one needs a person | I log in | I see both, with a link to what waits | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/browser/ConsoleBrowserTest.java 'ConsoleBrowserTest.theOverviewSaysWhatHappenedAndLeadsToIt') |
| 2 | A bank is working | I take it out of order and put it back | The page shows each change, and a payment made meanwhile is finished | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/browser/ConsoleBrowserTest.java 'ConsoleBrowserTest.anOperatorTakesABankDownAndPutsItBack') |
| 3 | A background job fails every time it runs | Half a minute has passed | The health check names the job | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/jobs/BackgroundJobsTest.java 'BackgroundJobsTest.aJobThatFailsEveryTimeIsReportedUntilARunSucceeds') |

### US23 – Try Everything in One Visit

**User Story:** As a visitor, I want to go from the homepage to a finished payment and a failure that Settle survives, so that I understand what it does.

**Acceptance Tests**

| # | Given | When | Then | Status |
|---|---|---|---|---|
| 1 | I have a computer or a phone | I sign up, pay, make mistakes, run failures and log out | Every step works, and the books are right afterwards | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/browser/FullJourneyBrowserTest.java 'FullJourneyBrowserTest.fromTheHomepageToLoggingOut') |
| 2 | I use a screen reader, or my eyesight is weak | I open any page | It keeps the accessibility rules that a program can check | [Pass](https://github.com/DiMpho-20/settle/blob/main/settle-core/src/test/java/dev/settle/core/browser/AccessibilityBrowserTest.java 'AccessibilityBrowserTest.everyPageKeepsTheRules') |
