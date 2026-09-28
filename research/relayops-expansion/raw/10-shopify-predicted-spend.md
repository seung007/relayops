[Help](/en)

[Log in](/en/user/login?returnTo=%2Fen%2Fmanual%2Fcustomers%2Fcustomer-segmentation%2Fpredicted-spend-tier)

Contents

[Home](/en)

[Customers](/en/manual/customers)

[Customer segmentation](/en/manual/customers/customer-segmentation)

Predicted spend tier
====================

Predicted spend tier is a prediction of your customers' spending potential in the future.

#### Note

To use predicted spend tier, your store must have made over 100 sales. Only customers who have made a purchase are included in the predicted spend tier calculations.

Predicted spend tier is estimated by analyzing your customers' past interactions with store including the following:

* how often a customer made purchases
* how much the customer spent on average per order compared to the overall average spent per order
* how many orders the customer placed
* how recently the customer placed their last order

If your store qualifies for predicted spend tier, then after the predictions are made, your customers are categorized into the following tiers:

* High
* Medium
* Low

On this page
------------

* [Predicted spend tier and customer segmentation](/en/manual/customers/customer-segmentation/predicted-spend-tier#predicted-spend-tier-and-customer-segmentation)
* [Using predicted spend tier to make strategy decisions](/en/manual/customers/customer-segmentation/predicted-spend-tier#using-predicted-spend-tier-to-make-strategy-decisions)

Predicted spend tier and customer segmentation
----------------------------------------------

You can use the predicted spend tiers in conjunction with customer segmentation to group similar customers together into a customer segment.

For example, if you want to create a customer segment of your high-value customers who subscribed to your marketing email, then in the [editor](/en/manual/customers/customer-segmentation/create-customer-segments#editor) on the **Customers** page, enter the following segment:

```
predicted_spend_tier = 'HIGH' AND email_subscription_status = 'SUBSCRIBED'
```

Learn more about [customer segmentation](/en/manual/customers/customer-segmentation).

#### Sidekick

You can [ask Sidekick](https://admin.shopify.com/sidekick) how many customers fall into each predicted spend tier, and have it build a segment query. Use a prompt such as `How many of my high predicted spend tier customers are subscribed to marketing emails`.

Using predicted spend tier to make strategy decisions
-----------------------------------------------------

You can use predicted spend tier in the following ways to develop strategies for increasing your sales:

* to analyze which customers are of high value to your store so that you can include them in a valued-customer marketing campaign
* to convert low-value customers into medium-value customers, and medium-value customers into high-value customers
* to encourage customers in a particular tier to make more purchases by offering them promotional codes for exclusive products
* to determine what type of products customers in a particular tier buy and offer those customers discounts on similar products

Understanding the value of a customer can help you to budget how much you should spend on acquiring new customers and to analyze the return on investment (ROI) from your marketing efforts.

Leave feedback

Chat with a human