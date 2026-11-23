# Student hosting options for a multi-node load test (~3 weeks)

Researched 2026-11-23. Offers change often, so re-check each source before you sign up.

## Question

Which hosted options (GitHub Student Pack partners, Azure for Students, other free tiers) can host
a multi-node benchmark setup (load generator + nginx LB + 2-3 Spring Boot app nodes + PostgreSQL
primary/replica + Redis, about 7 VMs) for about 3 weeks? For each option we want the credit, the usable
sizes, the limits, the cost of a repeatable test run, and the benchmarking pitfalls. Baseline and
improved versions must run on the same infrastructure. The lecturer requires a Kaggle CPU
verification run first.

## TL;DR

- **No free student offer covers 7 VMs cleanly.** Azure for Students ($100, no card) is capped at
  about **4 vCPUs per region** and restricted to a few policy-allowed regions, which is 2 small VMs, not 7.
- **DigitalOcean has left the GitHub Student Pack** (community reports: redemption ended 2026-07-31).
  Heroku's pack offer ($13/month) gives PaaS dynos, not VMs, so it cannot host this topology.
- **Best fit for benchmark validity: Hetzner Cloud CCX (dedicated vCPU), billed hourly.** 7 x CCX13
  costs about **EUR 0.42/h**, so 10 full test cycles cost less than EUR 10. It needs a card and has no
  student credit. The Create buttons showed "currently unavailable" on the day we checked.
- **Best free-credit fit: a new AWS account** ($100 sign-up credit, up to $100 more, 6 months).
  7 x t3.medium costs about $0.29/h before burst charges, up to about $0.85/h worst case. Run T3 in
  **Unlimited** mode, or use non-burstable sizes, so CPU credits never throttle a run.
- **Zero-card fallback:** Azure for Students with the stack co-located by docker-compose on 2 x
  B2as_v2 (4 vCPU total). That works for a functional demo but is weak for benchmarks: B-series
  burstable CPU runs at a 20-40% baseline once the credits run out.
- Whatever you pick: one region/AZ, record the instance types, warm up, repeat each run at least 3 times,
  and run baseline and improved back-to-back on the same VMs.

## Comparison

Cost per 1 h run assumes 7 VMs of about 2 vCPU each, on-demand, compute only (no disks, IPs or traffic).

| Option | Credit | Eligibility / card | Usable sizes | Quota / limits | ~Cost of 1 h run (7 nodes) | Verdict |
|---|---|---|---|---|---|---|
| Azure for Students | $100, 12 months | Full-time student 18+, no card | B-series burstable (B2ats_v2, B2als_v2, B2as_v2) recommended | ~4 vCPU regional quota (unverified official number); no quota increases; allowed-regions policy | Not possible at 7 x 2 vCPU. 2 x B2as_v2 fits the quota | Demo / co-located only |
| AWS new account (Free plan) | $100 + up to $100 more, 6 months | New account; card **(unverified)** | t3.micro/small, t4g.micro/small, c7i-flex.large, m7i-flex.large | New-account vCPU quota **(unverified)** | 7 x t3.medium = $0.29 + up to $0.56 Unlimited surcharge | Good free option |
| AWS Academy Learner Lab | Typically $100 **(unverified)** | Needs lecturer-run class | Up to *.large **(unverified)** | 32 vCPU / 9 instances, us-east-1/us-west-2, 4 h sessions **(unverified)** | Same as AWS | Good if the lecturer has it |
| Google Cloud trial | $300, 90 days | Card required | Any non-GPU type | No quota increases during the trial | Prices **(unverified)** | Usable; card + quota risk |
| GCP education coupon | Up to $50 per student via faculty **(unverified)** | Faculty applies | Any | Same as a normal account | Prices **(unverified)** | Only if the lecturer applies |
| Oracle Always Free | Free forever + $300 trial | Account (card **unverified**) | A1 Arm: 2 OCPU / 12 GB total; 2 x E2.1.Micro | Home region only; "out of host capacity" errors | $0, but cannot host 7 nodes | Too small |
| Hetzner Cloud | None | Card/PayPal **(unverified)** | CCX13 2 dedicated vCPU / 8 GB; CPX shared | Plans showed "currently unavailable" | 7 x CCX13 = EUR 0.415 | **Best for valid numbers** |
| DigitalOcean | Student $200 ended 2026-07-31 **(community report)**; normal $5 / 90 days | Card pre-auth ~$1 | Basic (shared) 2 vCPU / 4 GB; GP (dedicated) | Droplet limit **(unverified)** | 7 x Basic = $0.25; 7 x GP v5 from ~$0.63 | OK paid option |
| Heroku (GitHub pack) | $13/month x 24 | 18+, card required | Dynos (PaaS) | No VMs, no custom LB/replica | n/a | Not suitable |
| Kaggle | Free | Kaggle account | 1 notebook VM, ~4 CPU / 30 GB **(4 cores unverified)** | 12 h session | $0 | Only for the required verification run |

## Per option

### Azure for Students
- $100 credit to use within 12 months, no credit card, full-time students only, one per person,
  renewable yearly. When the credit runs out the subscription is disabled unless you switch to
  pay-as-you-go [1][2].
- Free services for 12 months: 750 h each of B1s, B2pts v2 and B2ats v2, plus 750 h of PostgreSQL
  Flexible Server Burstable B1MS [1].
- "Free Trial and Azure for Students subscriptions aren't eligible for limit or quota increases" [3].
  The default vCPU quota is not in the official docs. A Microsoft-badged reply and student reports cite
  **4 vCPUs** ("Keep under 4 cores") and recommend B2ats_v2/B2ts_v2/B2als_v2 [4] **(unverified
  officially; check *Usage + quotas* in your own subscription)**.
- Regions are limited by an "Allowed resource deployment regions" policy that differs per subscription.
  One student's list was Spain Central, Germany West Central, Poland Central, UAE North and Sweden
  Central [4][5]. Southeast Asia may not be on your list.
- Burstable sizes: B2ats_v2 (2 vCPU, 1 GiB) has a 20% base, 60 initial credits, earns 24 credits/h,
  max 576. B2as_v2 (2 vCPU, 8 GiB) has a 40% base [6]. Once the credits are spent the VM "is throttled back
  to its base CPU performance" [7].
- Retail Linux prices in southeastasia: B2ats_v2 $0.0118/h, B2s_v2 $0.106/h, D2as_v5 $0.108/h,
  F2s_v2 $0.098/h [8] (Linux inferred from the product name).
- Four teammates means four subscriptions, but they cannot share one VNet cheaply and the traffic would
  cross subscriptions. That is not a sound benchmark topology.

### AWS
- Accounts created on or after 2025-07-15 get a $100 sign-up credit and can earn up to $100 more. The Free plan
  lasts 6 months or until the credits run out. Free-tier-eligible types are t3.micro, t3.small, t4g.micro,
  t4g.small, c7i-flex.large and m7i-flex.large [9][10]. On the Free plan "You can't exceed your Free Tier
  limits" [10]. Whether Unlimited-mode surplus charges are allowed on it is **(unverified)**.
- t3.medium (2 vCPU, 4 GiB, 20% baseline per vCPU) costs $0.0418/h in us-east-1. t3.large costs $0.0835/h [11].
- T3 launches in Unlimited mode by default. After the accrued credits run out it bursts on surplus credits, billed
  if the 24 h average exceeds the baseline [12]. The surcharge is $0.05 per vCPU-hour for Linux [13]. In Standard
  mode the instance "gradually comes down to baseline" [12].
- AWS Academy Learner Lab (if the lecturer runs one): sizes nano to large, 32 vCPU / 9 instances per region,
  us-east-1/us-west-2 only, instances stop after a 4 h session [14] **(2021 course PDF via search; unverified
  for 2026)**.

### Google Cloud
- Free trial: $300 credit valid for 90 days. A card or other payment method is required. During the trial you
  cannot add GPUs or request quota increases [15]. The page does not state a vCPU cap.
- Free Tier: 1 e2-micro in us-west1/us-central1/us-east1 [15]. Not useful for load tests.
- Education credits: faculty apply, then students receive up to $50 coupons [16] **(Google help page
  seen only via search)**. Machine prices **(unverified; the pricing page did not render)**.

### Oracle Cloud Always Free
- A1 Flex: 1,500 OCPU-hours + 9,000 GB-hours per month, "equivalent to 2 OCPUs and 12 GB", as 1-2
  instances. Plus 2 x VM.Standard.E2.1.Micro (1/8 OCPU, 1 GB). Plus a 10 Mbps flexible LB and 200 GB of
  block storage, all in the home region [17].
- "Out of host capacity" errors happen. Idle instances (95th-percentile CPU < 20% over 7 days) can be
  reclaimed [17]. There is a $300 trial credit [17]; its duration is **(unverified)**.
- Too little capacity for 7 nodes, and an Arm/x86 mix complicates comparisons.

### Hetzner Cloud
- General Purpose CCX (dedicated vCPU): CCX13 has 2 vCPU / 8 GB / 80 GB for EUR 0.0593/h (EUR 36.99/month in HEL1,
  EUR 54.49/month in SIN1). CCX23 has 4 vCPU / 16 GB for EUR 0.1178/h [18].
- Regular Performance CPX (shared): CPX22 has 2 vCPU / 4 GB for EUR 0.0272/h. Shared plans suit "variable usage
  patterns rather than sustained high workloads" and share hardware with "neighbors" [19][20].
- Locations: Germany, Finland, Singapore, USA [20]. On 2026-11-23 the plan pages showed "This product is
  currently unavailable" [18][19]. Check the console before you rely on it.
- No student credit. Payment and verification requirements are **(unverified)**.

### DigitalOcean
- The GitHub-pack $200 credit ended: no redemption after 2026-07-31 and credits expired 2026-08-01 according to a
  community post; no GitHub staff statement [21] **(unverified officially)**. The current page shows a
  standard $5 / 90-day credit [22].
- Basic (shared) 2 vCPU / 4 GiB costs $0.03571/h. General Purpose v5 (dedicated) starts at $0.09/h [22].

### Heroku and Kaggle
- Heroku: $13/month for 24 months, card required, 18+ [23]. It runs dynos, not VMs. You cannot place your own LB,
  PG replica or load generator there.
- Kaggle: CPU sessions run 12 h with 30 GB RAM. 4 cores is reported only by third parties [24] **(unverified;
  the docs page did not render)**. Use it for the required verification run only; it is a single box.

## Benchmarking pitfalls and mitigations

| Pitfall | Why it matters | Mitigation |
|---|---|---|
| Burst credits (Azure B, AWS T) | B2ats_v2 at 100% on 2 vCPU uses net 1.6 credits/min ((20x2-100x2)/100 [7]). Its 60 initial credits last about 37 min, then it drops to 20% | Avoid burstable sizes for the measured tier. On AWS T use Unlimited. Otherwise start every run with an equal credit balance and record the credit metric |
| Shared vCPU / noisy neighbours | Hetzner CPX and DO Basic share hosts [20][22], so variance between runs goes up | Use dedicated vCPU (CCX, DO GP, AWS c7i/m7i, Azure D/F) for app and DB nodes |
| Unequal infrastructure | Baseline and improved must match (course rule) | Use the same IaC script, instance types, region/AZ and image. Run A then B then A on the same VMs |
| Cross-region / cross-subscription network | Adds latency and jitter | Keep all nodes in one region and AZ, using private IPs |
| Load generator saturation | k6/Gatling becomes the bottleneck | Give it its own node, watch its CPU, keep it below about 70% |
| JVM warm-up (JIT, pools) | The first minutes are slower | Discard a 3-5 min warm-up phase and only measure steady state |
| Single runs | One run is anecdotal | Do at least 3 repetitions, report median and p95/p99 with spread |
| Unrecorded environment | Results cannot be reproduced | Log instance type, CPU model (`lscpu`), region/AZ, kernel, JDK and PG versions with each result |
| Co-locating with docker-compose | The LB, app and DB compete for the same CPU | Pin cores with `cpuset` and state it in the report |

## Sample cost calculation

One test cycle = provision + 10 min warm-up + baseline (3 x 10 min) + improved (3 x 10 min) + teardown,
about **1.5 h** of 7 VMs.

| Setup | Hourly (7 nodes) | Per cycle (1.5 h) | 10 cycles over 3 weeks |
|---|---|---|---|
| Hetzner 7 x CCX13 (dedicated) | 7 x 0.0593 = EUR 0.415 [18] | EUR 0.62 | EUR 6.2 |
| AWS 7 x t3.medium, Unlimited, worst case all at 100% | 7 x (0.0418 + 2 x 0.8 x 0.05) = $0.85 [11][13] | $1.28 | $12.8 (inside the $100 credit) |
| DO 7 x Basic 2 vCPU / 4 GiB (shared) | 7 x 0.03571 = $0.25 [22] | $0.38 | $3.8 |
| Azure southeastasia 7 x D2as_v5 (pay-as-you-go, *not* Students quota) | 7 x 0.108 = $0.756 [8] | $1.13 | $11.3 |

Extra costs to add: disks, public IPv4 and traffic **(unverified amounts)**. Deleting the VMs after each cycle
(not just stopping them) keeps the 3-week total to the cycles above.

## Sources

1. Azure for Students page: https://azure.microsoft.com/en-us/free/students
2. Azure for Students FAQ: https://azure.microsoft.com/en-us/free/free-account-students-faq
3. Azure subscription limits: https://learn.microsoft.com/en-us/azure/azure-resource-manager/management/azure-subscription-service-limits
4. MS Tech Community, Azure for Students SKU/quota/policy restrictions (2026-06): https://techcommunity.microsoft.com/discussions/microsoft-learn-for-educators/sku-quota-and-policy-restrictions-on-azure-for-students-and-free-subscriptions/4525160
5. MS Q&A, allowed regions: https://learn.microsoft.com/en-us/answers/questions/5782564/azure-for-students-subscription-requestdisallowedb
6. Basv2 / Bsv2 sizes: https://learn.microsoft.com/en-us/azure/virtual-machines/sizes/general-purpose/basv2-series , https://learn.microsoft.com/en-us/azure/virtual-machines/sizes/general-purpose/bsv2-series
7. B-series CPU credit model: https://learn.microsoft.com/en-us/azure/virtual-machines/sizes/b-series-cpu-credit-model
8. Azure Retail Prices API (southeastasia): https://prices.azure.com/api/retail/prices
9. AWS Free Tier: https://aws.amazon.com/free/
10. EC2 Free Tier usage: https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ec2-free-tier-usage.html
11. EC2 T3: https://aws.amazon.com/ec2/instance-types/t3/
12. Burstable credit concepts: https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/burstable-credits-baseline-concepts.html
13. EC2 on-demand pricing (Unlimited mode): https://aws.amazon.com/ec2/pricing/on-demand/
14. AWS Academy: https://aws.amazon.com/training/awsacademy/ ; Learner Lab limits PDF (2021): https://cyberlab.pacific.edu/courses/comp175/resources/aws-academy/AWS_Academy_Learner_Lab-Foundational_Services.pdf
15. GCP free features: https://docs.cloud.google.com/free/docs/free-cloud-features
16. Google Cloud for Education credits: https://support.google.com/google-cloud-higher-ed/answer/10322773
17. OCI Always Free: https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm
18. Hetzner General Purpose: https://www.hetzner.com/cloud/general-purpose
19. Hetzner Regular Performance: https://www.hetzner.com/cloud/regular-performance
20. Hetzner Cloud overview: https://www.hetzner.com/cloud
21. GitHub community, DigitalOcean leaving the pack: https://github.com/orgs/community/discussions/201240
22. DigitalOcean droplet pricing: https://www.digitalocean.com/pricing/droplets
23. Heroku for GitHub Students: https://www.heroku.com/github-students
24. Kaggle runtime update: https://www.kaggle.com/discussions/product-feedback/302908 ; docs: https://www.kaggle.com/docs/notebooks
25. GitHub Student Developer Pack: https://education.github.com/pack
