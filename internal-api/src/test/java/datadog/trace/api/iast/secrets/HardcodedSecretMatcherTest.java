package datadog.trace.api.iast.secrets;

import static org.junit.jupiter.api.Assertions.assertTrue;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

// public so TableTest can use the type converter declared below
public class HardcodedSecretMatcherTest {
  // fake secret split in sampleFirst10 and sampleRest to avoid the secret to be detected by github
  // secret scanner
  @TableTest({
      "scenario                           | matcher                            | "
      + "sampleFirst10 | sampleRest                                                        "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                       ",
      "ADOBE_CLIENT_SECRET                | ADOBE_CLIENT_SECRET                | 'p8e-"
      + "ea4523'  | '7a35f0AF375A183d8dAF49C3C4'                                           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                  ",
      "AGE_SECRET_KEY                     | AGE_SECRET_KEY                     | 'AGE-"
      + "SECRET'  | '-KEY-1QQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQQ'     "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                  ",
      "ALIBABA_ACCESS_KEY_ID              | ALIBABA_ACCESS_KEY_ID              | "
      + "'LTAItg369c'  | 's8bp3u203bqrmh'                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                       ",
      "AUTHRESS_SERVICE_CLIENT_ACCESS_KEY | AUTHRESS_SERVICE_CLIENT_ACCESS_KEY | 'sc_"
      + "n69s5dr'  | 'ssm6idmao8bg4cwog8o.0ly2k1.acc_gj4od-aqtd8myn4wtqfn21s4ur."
      + "4i7xysqh4xw_h70emkz3m/3hofr_r5a8zxkj2vn+lhdb=u=ve0hx_5e8t0isbs5-x3m'              "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                              ",
      "AWS_ACCESS_TOKEN                   | AWS_ACCESS_TOKEN                   | "
      + "'A3T56TANU5'  | '4GMGU8S9KF'                                                      "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                       ",
      "CLOJARS_API_TOKEN                  | CLOJARS_API_TOKEN                  | "
      + "'CLOJARS_0i'  | 'djdlux73zfvhxl3eppl3wgvqbo6qt7w1f4zh59q4qijcmzp680q6q6w6yx'      "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                       ",
      "DATABRICKS_API_TOKEN               | DATABRICKS_API_TOKEN               | "
      + "'dapic50e61'  | '7b633eh90gh81cg9a0604fed61'                                      "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                       ",
      "DIGITALOCEAN_ACCESS_TOKEN          | DIGITALOCEAN_ACCESS_TOKEN          | 'doo_v1_"
      + "1e0'  | 'ee3c62c8d6a7c8adc3a5f92af8fe48fd78b152ced62fecfd455013bf6277d'           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "DIGITALOCEAN_PAT                   | DIGITALOCEAN_PAT                   | 'dop_v1_"
      + "5fb'  | '9912143ef1a992d9c28c691f72737ba540f01935f5bf06e596056cfa1c597'           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "DIGITALOCEAN_REFRESH_TOKEN         | DIGITALOCEAN_REFRESH_TOKEN         | 'dor_v1_"
      + "df1'  | '6ad632305130d6d3b39d96e764c5fbf2d71cb1bcb95b19364ebeec1a60a80'           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "DOPPLER_API_TOKEN                  | DOPPLER_API_TOKEN                  | 'dp.pt."
      + "eweb'  | 'gljbrvs2dabfm2dlca8cibnqoyqh1g4d9p2ktv3'                                "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                ",
      "DUFFEL_API_TOKEN                   | DUFFEL_API_TOKEN                   | 'duffel_"
      + "tes'  | 't_3tcs-ydi5d6d0b5f_5z5flb_h-g9=54sirn3=9t4xiq'                           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "DYNATRACE_API_TOKEN                | DYNATRACE_API_TOKEN                | 'dt0c01."
      + "d5k'  | '5wrlo9pn95hhurlod3puc."
      + "4qi65si4ye41ko4t27qawulaz5fxpnxlim1acse6fegdn2g7utbsec6kfig9nuok'                 "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                ",
      "EASYPOST_API_TOKEN                 | EASYPOST_API_TOKEN                 | "
      + "'EZAKtt7w3r'  | 'k3t5rniw7zid6mfgfqr54lfsuz6w4jik0c0yuho66vjjfrs7'                "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                       ",
      "FLUTTERWAVE_PUBLIC_KEY             | FLUTTERWAVE_PUBLIC_KEY             | "
      + "'FLWPUBK_TE'  | 'ST-gg0c9393af6025309g72039a29ea7gbd-X'                           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                       ",
      "FRAMEIO_API_TOKEN                  | FRAMEIO_API_TOKEN                  | 'fio-u-"
      + "nt83'  | 'f4q4bv9yql6x5hf0n52prw=o95zixujk325vp5rccqfzqqch_uxu4tlv5c7i'           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                ",
      "GCP_API_KEY                        | GCP_API_KEY                        | "
      + "'AIzai1v3as'  | '5PbHXOgK1RKzVlTG5xkUHRFlMyDAO'                                   "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                       ",
      "GITHUB_APP_TOKEN                   | GITHUB_APP_TOKEN                   | 'ghu_"
      + "39GyMb'  | 'aIlk2UMGTkC9WCDlpe9AjRNZa1WZQW'                                       "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                  ",
      "GITHUB_FINE_GRAINED_PAT            | GITHUB_FINE_GRAINED_PAT            | 'github_"
      + "pat'  | '_VMGTQQzm696ggAKIXshhL_jEykw_CeFYMZtINz78MKuw2zE0rO_"
      + "bTrnVt1lvkALTv8ui61Wok9w0wOBZHw'                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                    ",
      "GITHUB_OAUTH                       | GITHUB_OAUTH                       | 'gho_"
      + "Odt4lB'  | 'yfKdBNbYB0U5lTpRBQJVmoErmOO1WE'                                       "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                  ",
      "GITHUB_PAT                         | GITHUB_PAT                         | 'ghp_"
      + "fBQzYM'  | 'nf597ah8u5ntrqWYk5AE9PUzavWCaI'                                       "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                  ",
      "GITLAB_PAT                         | GITLAB_PAT                         | 'glpat-"
      + "bwYP'  | 'WGJzpjOj1VD8ddYr'                                                       "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                ",
      "GITLAB_RRT                         | GITLAB_RRT                         | "
      + "'GR1348941E'  | 'VvT-h2LnhGdYufAuClu'                                             "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                       ",
      "GRAFANA_API_KEY                    | GRAFANA_API_KEY                    | "
      + "'eyJrIjoiMu'  | "
      + "'VlNRzi0i6l0qAIr1rBbVdxHK8xtbvPpuaIIQv9MLfsslGxObwsncb1RieDSByZwr6GP19aGryQzuFfELj"
      + "SoClNSj1jvsqKWF5ApAhWbVm6nLBgd88HcgvtFtxqAaoYAn3tyEzEnN1SapjHhUGxtjs0UL46M1VBrN5AR"
      + "RrZJ4dPocTaJqIqT1pb4DYnJ31w1zlMtjzPmrnyFdL22ewfspszieFO3EPPDrYz1Grk12DlN0Vb1gupHVD"
      + "LHvoOdkWhbYvYFWAwwLozlGlsJnXWUkIrnMrFcdGRgfKzF6Weg825rNkBK6F0NAN0QDv2p5UTFXTF5wmMQ"
      + "20WrMAZmp5fXQEfSTiCLdzknjzT3eFXT2jUK=='",
      "GRAFANA_CLOUD_API_TOKEN            | GRAFANA_CLOUD_API_TOKEN            | 'glc_"
      + "WR//07'  | '0UzznOlByCQtIXsgHljMgruVbKf/1N2l0pAAFseJv3=='                         "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                  ",
      "GRAFANA_SERVICE_ACCOUNT_TOKEN      | GRAFANA_SERVICE_ACCOUNT_TOKEN      | 'glsa_"
      + "BqWzJ'  | 'YbmaIkcWctkLkLo3dWqaaHYbn3b_aD529BdD'                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                 ",
      "HASHICORP_TF_API_TOKEN             | HASHICORP_TF_API_TOKEN             | "
      + "'i5pwlaofyh'  | 'djit.atlasv1.0q1lbg4jfbcm9-hu2u0jsk4ed=l_0ngbxs_"
      + "wngdbrylwk1tis0o2vm7qyxhc85v'                                                     "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                        ",
      "JWT                                | JWT                                | "
      + "'ey1bSB8MlJ'  | 'AOW18m0zEfEa.eyBFsOK9V_cjQeFUo_do3FZu6H-CBXYK."
      + "uI1CJC0BRDMzHjYFFO='                                                              "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                          ",
      "LINEAR_API_KEY                     | LINEAR_API_KEY                     | 'lin_"
      + "api_h7'  | '6hbqr9ghnpgv34moysa804csbt3aiu8ezhq66h'                               "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                  ",
      "NPM_ACCESS_TOKEN                   | NPM_ACCESS_TOKEN                   | 'npm_"
      + "xf1k0e'  | 'txtu0e03jgbfto7gf82qc6voqsq9m2'                                       "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                  ",
      "OPENAI_API_KEY                     | OPENAI_API_KEY                     | 'sk-"
      + "ItwG2qC'  | 'ECosBbzUvXKE9T3BlbkFJEqeNdignOTCDnDZl2d3R'                           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                   ",
      "PLANETSCALE_API_TOKEN              | PLANETSCALE_API_TOKEN              | 'pscale_"
      + "tkn'  | '_59.j4niv2=s5d6a49ku9=a.1oa_i6hjm5uel=l8_eymq3'                          "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "PLANETSCALE_OAUTH_TOKEN            | PLANETSCALE_OAUTH_TOKEN            | 'pscale_"
      + "oau'  | 'th_cxbirnget59m93o.3u0g.w127yqv5m1w_0_phx49f1anpypexe853x'               "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "PLANETSCALE_PASSWORD               | PLANETSCALE_PASSWORD               | 'pscale_"
      + "pw_'  | 'nj4rx.2g0q86hcbl96fok5u7.6==g=uylmfbmhsfpb.my0a'                         "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "PREFECT_API_TOKEN                  | PREFECT_API_TOKEN                  | 'pnu_"
      + "xyy0hr'  | '9klt8733s80dj9b9mmz442tt64clk3'                                       "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                  ",
      "PRIVATE_KEY                        | PRIVATE_KEY                        | '-----"
      + "BEGIN'  | 'SDC5BPRIVATE KEY------- -KEY----'                                      "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                 ",
      "PYPI_UPLOAD_TOKEN                  | PYPI_UPLOAD_TOKEN                  | 'pypi-"
      + "AgEIc'  | 'HlwaS5vcmc-5ntvFVbG5vofVEq8FJMbR9unZJkZFcbrDXIv6bpcN_9w5L9kZtnA'       "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                 ",
      "README_API_TOKEN                   | README_API_TOKEN                   | 'rdme_"
      + "4z76d'  | 'm71aaql8q977bxr1ij98zhgaan3o5hxh43dzyg9sp809wqy8sbwp77ne11axw6cil'     "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                 ",
      "RUBYGEMS_API_TOKEN                 | RUBYGEMS_API_TOKEN                 | "
      + "'rubygems_b'  | 'd36bae1261df247873de80998cf728148010593c1044201'                 "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                       ",
      "SCALINGO_API_TOKEN                 | SCALINGO_API_TOKEN                 | 'tk-us-"
      + "X_nP'  | 'fElYN1l2-N-3_HDknDl5af0FZtzFTwgIQ2LBmRX4WUk0'                           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                ",
      "SENDGRID_API_TOKEN                 | SENDGRID_API_TOKEN                 | 'SG.4zb_"
      + "m4m'  | '6mza01.mr1fzurif_b-v1mfk=acb0ovqx63oiw5u2srcxvl.wud=njyugod'             "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "SENDINBLUE_API_TOKEN               | SENDINBLUE_API_TOKEN               | "
      + "'xkeysib-49'  | '4bc5a5578fd17d7b4f5b1ce3afddc71c76608713e535480f4b559311624522-"
      + "d6evcprg45e21vu8'                                                                 "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                         ",
      "SHIPPO_API_TOKEN                   | SHIPPO_API_TOKEN                   | 'shippo_"
      + "liv'  | 'e_872bc6ceef3fc6b6a172ef8c8777648d3264938c'                              "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "SHOPIFY_ACCESS_TOKEN               | SHOPIFY_ACCESS_TOKEN               | 'shpat_"
      + "d042'  | '180a41fb8DaeEc5cd1c03fCC3A3E'                                           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                ",
      "SHOPIFY_CUSTOM_ACCESS_TOKEN        | SHOPIFY_CUSTOM_ACCESS_TOKEN        | 'shpca_"
      + "Fb9a'  | 'Db0D9Cb8e1243E8f89FEe9CFeBD7'                                           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                ",
      "SHOPIFY_PRIVATE_APP_ACCESS_TOKEN   | SHOPIFY_PRIVATE_APP_ACCESS_TOKEN   | 'shppa_"
      + "2DBa'  | 'daae3efa1F142964eE00F5E3af18'                                           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                ",
      "SHOPIFY_SHARED_SECRET              | SHOPIFY_SHARED_SECRET              | 'shpss_"
      + "4495'  | 'Ee1f50D1f05c3Faac2ef0b588bba'                                           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                ",
      "SLACK_APP_TOKEN                    | SLACK_APP_TOKEN                    | 'xapp-0-"
      + "8OF'  | '8-9-3m4nq'                                                               "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "SLACK_BOT_TOKEN                    | SLACK_BOT_TOKEN                    | 'xoxb-"
      + "15227'  | '54902-2464785361518HyHvkBIs'                                           "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                 ",
      "SLACK_CONFIG_ACCESS_TOKEN          | SLACK_CONFIG_ACCESS_TOKEN          | 'xoxe."
      + "xoxb-'  | '6-"
      + "ADPTFBG55CX85BUF049LCDMPWLWY1GPFZM0FB06X2TK6O9D12ZWV7KY60A73PRDZXSITKODA8LTT2QBWH4"
      + "6CT3HOY3OB2DIKPVI60UQNVWXV1EDK8LVUVBF3K45Q9CH4DIDHHF5XOSR7FWXT0ECRRXYOPPV6Y9NTO2SS"
      + "B'                                                                                "
      + "                                                                                  "
      + "                                    ",
      "SLACK_CONFIG_REFRESH_TOKEN         | SLACK_CONFIG_REFRESH_TOKEN         | 'xoxe-7-"
      + "U9C'  | "
      + "'Y1CH1SXAGCSPRP4J2SV769RZTX337K6RXAE904ZRKNZVODIB0A959CFYJNYDZ4C5GB2RK5S83EWSK6KPP"
      + "2C7KBSU4QZNFV1QL3PNL105RAB5QWNNCJY71EUFSHX4FF2HMFHQR7DYBGQJ9XE'                   "
      + "                                                                                  "
      + "                                                                                  "
      + "                                       ",
      "SLACK_LEGACY_BOT_TOKEN             | SLACK_LEGACY_BOT_TOKEN             | 'xoxb-"
      + "03399'  | '8612-0hg3TuoZGrz43jja3JPs'                                             "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                 ",
      "SLACK_LEGACY_TOKEN                 | SLACK_LEGACY_TOKEN                 | 'xoxo-"
      + "919-6'  | '-9-BFa'                                                                "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                 ",
      "SLACK_LEGACY_WORKSPACE_TOKEN       | SLACK_LEGACY_WORKSPACE_TOKEN       | 'xoxa-8-"
      + "rLN'  | 'QSjus3e'                                                                 "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "SLACK_USER_TOKEN                   | SLACK_USER_TOKEN                   | 'xoxp-"
      + "34943'  | '81272010-2723063352185-7296143369223-"
      + "fDEmEz6Us9YZMb5SsErsEIuBbMI3evfVpD'                                               "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + " ",
      "SLACK_WEBHOOK_URL                  | SLACK_WEBHOOK_URL                  | 'https:"
      + "//ho'  | 'oks.slack.com/services/XssFMcvHiQCwOpnXsIajWjSGG65BipsmGAadvDjcNA9rEN'  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                ",
      "SQUARE_ACCESS_TOKEN                | SQUARE_ACCESS_TOKEN                | 'sq0atp-"
      + "uVR'  | '46fYcoNy8f989Ena4Ch'                                                     "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "SQUARE_SECRET                      | SQUARE_SECRET                      | 'sq0csp-"
      + "c06'  | 'x2id4UZI5swWWOMU582lpMUOOIa04CHr40jWwAIT'                                "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                               ",
      "STRIPE_ACCESS_TOKEN                | STRIPE_ACCESS_TOKEN                | 'sk_"
      + "test_c1'  | 'a8p96ppl3k9akka8sxj7w'                                               "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                   ",
      "TWILIO_API_KEY                     | TWILIO_API_KEY                     | "
      + "'SKDE6fDCca'  | '7AFB6C77dFFF4fEE0b2E24bf'                                        "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                       ",
      "VAULT_BATCH_TOKEN                  | VAULT_BATCH_TOKEN                  | 'hvb."
      + "dmd-vw'  | 'mdhtm-"
      + "0wj0d5i3qj2pv2fzyl81y2qz28llp6mdzk3dg5ien2t6w0p4qzq7wxn9gv9gt8ow9z1l_"
      + "bs5c4o7jwdcst71pqsb959x7bwqo889_"
      + "d6ohx54jr0wr7zabygsg0oee79ah9smzgdpyst3xz4rfnfaowp11p2k11km04wl_n9l4knufp7s79-"
      + "328yxu3wjq408ihd4'                                                                "
      + "                                                                                  "
      + "                 ",
      "VAULT_SERVICE_TOKEN                | VAULT_SERVICE_TOKEN                | 'hvs."
      + "ypqt_8'  | '0nsywcmblez3j7raibo0n1ynfil_yr85zdkx1bm6zs53qpk4nygpejv_"
      + "0fto2np6i6dgx6lg0ta677819tw-ks0qul9wu'                                            "
      + "                                                                                  "
      + "                                                                                  "
      + "                                                                "
  })
  void testMatchers(HardcodedSecretMatcher matcher, String sampleFirst10, String sampleRest) {
    assertTrue(matcher.matches(sampleFirst10 + sampleRest));
  }

  /**
   * Resolves {@link HardcodedSecretMatcher} constant names.
   */
  @TypeConverter
  public static HardcodedSecretMatcher toMatcher(String name) throws ReflectiveOperationException {
    return (HardcodedSecretMatcher) HardcodedSecretMatcher.class.getField(name).get(null);
  }
}
